package de.tum.bgu.msm.health;

import cern.colt.map.tfloat.OpenIntFloatHashMap;
import com.google.common.collect.Iterables;
import com.google.common.math.LongMath;
import de.tum.bgu.msm.container.DataContainer;
import de.tum.bgu.msm.data.*;
import de.tum.bgu.msm.data.job.JobMCR;
import de.tum.bgu.msm.data.person.Gender;
import de.tum.bgu.msm.data.person.Person;
import de.tum.bgu.msm.data.travelTimes.SkimTravelTimes;
import de.tum.bgu.msm.health.data.*;
import de.tum.bgu.msm.health.diseaseModelOffline.HealthExposuresReader;
import de.tum.bgu.msm.health.injury.AccidentType;
import de.tum.bgu.msm.health.io.LinkInfoReader;
import de.tum.bgu.msm.health.io.ActivityLocationInfoReader;
import de.tum.bgu.msm.health.io.TripExposureWriter;
import de.tum.bgu.msm.health.io.TripReaderHealth;
import de.tum.bgu.msm.health.noise.NoiseMetrics;
import de.tum.bgu.msm.models.AbstractModel;
import de.tum.bgu.msm.models.ModelUpdateListener;
import de.tum.bgu.msm.properties.Properties;
import de.tum.bgu.msm.util.concurrent.ConcurrentExecutor;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.locationtech.jts.geom.Coordinate;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.TransportMode;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.network.Node;
import org.matsim.api.core.v01.population.PopulationFactory;
import org.matsim.contrib.analysis.vsp.traveltimedistance.TripsExtractor;
import org.matsim.contrib.dvrp.trafficmonitoring.TravelTimeUtils;
import org.matsim.contrib.emissions.Pollutant;
import org.matsim.core.config.Config;
import org.matsim.core.config.ConfigGroup;
import org.matsim.core.controler.ControlerDefaults;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.population.PopulationUtils;
import org.matsim.core.router.speedy.SpeedyALTFactory;
import org.matsim.core.router.util.LeastCostPathCalculator;
import org.matsim.core.router.util.TravelDisutility;
import org.matsim.core.router.util.TravelTime;
import org.matsim.core.scenario.MutableScenario;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.core.utils.geometry.CoordUtils;
import org.matsim.vehicles.MatsimVehicleReader;
import org.matsim.vehicles.Vehicle;
import org.matsim.vehicles.VehicleType;
import org.matsim.vehicles.VehicleUtils;
import org.matsim.vehicles.VehiclesFactory;
import routing.BicycleConfigGroup;
import routing.TransportModeNetworkFilter;
import routing.WalkConfigGroup;
import routing.components.Gradient;
import routing.components.JctStress;
import routing.components.LinkAmbience;
import routing.components.LinkStress;
import routing.travelDisutility.ActiveDisutilityPrecalc;
import routing.travelTime.BicycleLinkSpeedCalculatorImpl;
import routing.travelTime.BicycleTravelTime;
import routing.travelTime.WalkLinkSpeedCalculatorImpl;
import routing.travelTime.WalkTravelTime;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;

public class HealthExposureModelMCR extends AbstractModel implements ModelUpdateListener {
    private int latestMatsimYear = -1;
    private int latestMITOYear = -1;
    private static final Logger logger = LogManager.getLogger(HealthExposureModelMCR.class);
    private Map<Integer, Trip> mitoTrips = new HashMap<>();
    private final Config initialMatsimConfig;
    private MutableScenario scenario;
    private List<Day> simulatedDays;
    // air pollution normalisation factor K by pollutant (pm2.5, no2), fixed for all exposure years of the run
    private double[] airNormalisationK = null;
    private final String[] airNormalisationKSource = new String[2];
    private List<Day> weekdays = Arrays.asList(Day.monday,Day.tuesday,Day.wednesday,Day.thursday,Day.friday);
    // private Map<Day, Map<String, Map<Id<Link>, Map<Integer, Integer>>>> trafficFlowsByDayModeLinkHour = new HashMap<>();
    private Map<Day, Map<String, Map<Id<Link>, Map<Integer, Integer>>>> trafficFlowsByDayModeLinkHour = new ConcurrentHashMap<>();

    // Data that is the same for several days/modes is loaded once and kept until another day needs different data.
    // Days are simulated in order, so only one day's data is held at a time.
    private Day loadedLinkDataDay = null;
    private Day loadedLocationDataDay = null;
    private Network network = null;
    private Network activeNetwork = null;
    private TravelTime carTravelTime = null;
    private Day carTravelTimeDay = null;

    public HealthExposureModelMCR(DataContainer dataContainer, Properties properties, Random random, Config config) {
        super(dataContainer, properties, random);
        this.initialMatsimConfig = config;
        //simulatedDays = Arrays.asList(Day.sunday,Day.saturday,Day.thursday);
        //simulatedDays = Arrays.asList(Day.sunday);
        simulatedDays = Arrays.asList(Day.sunday, Day.saturday, Day.friday, Day.thursday, Day.wednesday, Day.tuesday, Day.monday);
    }

    @Override
    public void setup() {
        if (properties.healthData.baseExposureFile != null) {
            new HealthExposuresReader().readData((HealthDataContainerImpl) dataContainer,properties.healthData.baseExposureFile);
        }
    }

    @Override
    public void prepareYear(int year) {}

    @Override
    public void endYear(int year) {
        //TODO: clean up the code to be compatible for different simulation setting
        if((properties.healthData.baseExposureFile == null && year == properties.main.startYear) || properties.healthData.exposureModelYears.contains(year)) {
            logger.warn("Health model end year:" + year);
            TreeSet<Integer> sortedYears = new TreeSet<>(properties.transportModel.transportModelYears);
            latestMatsimYear = sortedYears.floor(year);
            latestMITOYear = year;
            // travel times come from the events of the latest MATSim year, which can differ between exposure years
            carTravelTime = null;
            carTravelTimeDay = null;
            List<Day> completedDays = new ArrayList<>();

            Map<Integer, Trip> mitoTripsAll = new TripReaderHealth().readData(properties.main.baseDirectory + "scenOutput/"
                    + properties.main.scenarioName + "/" + latestMITOYear + "/microData/trips.csv");

            // todo: extract subset for testing !!
            //mitoTripsAll = TripSelector.selectRandomSubset(mitoTripsAll, 100, random);

            //
            // Readin full network
            // TODO simplify this
            //Set<Id<Link>> allLinks = scenario.getNetwork().getLinks().keySet();
            Network networkFull = NetworkUtils.readNetwork(initialMatsimConfig.network().getInputFile());


            //clear the health data from last exposure model year
            for(Person person : dataContainer.getHouseholdDataManager().getPersons()) {
                ((PersonHealth) person).resetHealthData();
            }

            // process ndvi data
            processNdviData(NetworkUtils.readNetwork(initialMatsimConfig.network().getInputFile()));

            // Initialize the table to count the flows for the injury model
            initializeTrafficFlows();

            // assemble travel-activity health exposure data
            for(Day day : simulatedDays){
                logger.warn("Health model setup for " + day);

                // Use 'thursday' for weekdays in healthDataAssembler, otherwise use the actual day
                Day dayForHealthData = getHealthDataDay(day);

                loadLinkData(dayForHealthData);
                logger.warn("Link info for " + dayForHealthData + " loaded.");

                loadLocationData(dayForHealthData);
                logger.warn("Activity info for " + dayForHealthData + " loaded.");

                logger.warn("Run health exposure model for " + day);

                for(Mode mode : Mode.values()){
                        switch (mode) {
                            case autoDriver:
                            case autoPassenger:
                            case bicycle:
                            case walk:
                            case pt:
                            /*
                            if(Day.thursday.equals(day)){ // trips during weekdays
                                mitoTrips = mitoTripsAll.values().stream().
                                        filter(trip -> trip.getTripMode().equals(mode) & weekdays.contains(trip.getDepartureDay())).
                                        collect(Collectors.toMap(Trip::getId,trip -> trip));
                            }else { // trips during weekends
                                mitoTrips = mitoTripsAll.values().stream().
                                        filter(trip -> trip.getTripMode().equals(mode) & trip.getDepartureDay().equals(day)).
                                        collect(Collectors.toMap(Trip::getId,trip -> trip));
                            }

                             */
                                // Filter trips for the specific day only

                                mitoTrips = mitoTripsAll.values().stream()
                                        .filter(trip -> trip.getTripMode().equals(mode) && trip.getDepartureDay().equals(day))
                                        .collect(Collectors.toMap(Trip::getId, trip -> trip));

                            System.out.println("Number of trips for day " + day + " and mode " + mode + ": " + mitoTrips.size());




                            /*
                            mitoTrips = mitoTripsAll.values().stream()
                                    .filter(trip -> trip.getTripMode().equals(mode) && trip.getDepartureDay().equals(day))
                                    .limit(10000) // Test with 10K trips
                                    .collect(Collectors.toMap(Trip::getId, trip -> trip));

                             */


                                healthDataAssembler(latestMatsimYear, dayForHealthData, mode);
                                final String outputDirectory = properties.main.baseDirectory + "scenOutput/" + properties.main.scenarioName + "/" + year + "/";
                                String filett = outputDirectory
                                        + "healthIndicators"
                                        + "_" + day
                                        + "_" + mode
                                        + ".csv";
                                new TripExposureWriter().writeMitoTrips(mitoTrips, filett);
                                break;
                            default:
                                logger.warn("No exposure model for mode: " + mode);
                        }
                        mitoTrips.clear();
                        mitoTrips = null; // Optional: nullify if not reused immediately
                        mitoTrips = new HashMap<>(); // Reinitialize for next mode

                }

                // Track completed simulated days
                completedDays.add(day);

                //
                checkAccumulatedRisksByModeDayHour(networkFull, day, (HealthDataContainerImpl) dataContainer, trafficFlowsByDayModeLinkHour);

                // update injury risks here
                RunLinkToPersonInjuryRisks(networkFull);

                writeAndClearTrafficFlows(year, networkFull, day);

                //
                /*
                if(completedDays.contains(Day.sunday)){
                    ((DataContainerHealth) dataContainer).getLinkInfoByDay(Day.sunday).values().forEach(linkInfo -> {linkInfo.reset();});
                } else if(completedDays.contains(Day.saturday)) {
                    ((DataContainerHealth) dataContainer).getLinkInfoByDay(Day.saturday).values().forEach(linkInfo -> {
                        linkInfo.reset();
                    });
                }
                if (weekdays.stream().allMatch(completedDays::contains)) {
                    logger.info("All weekdays (Monday to Friday) have been processed and are stored in completedDays.");
                    ((DataContainerHealth) dataContainer).getLinkInfoByDay(Day.thursday).values().forEach(linkInfo -> {
                        linkInfo.reset();
                    });
                }
                 */
            }

            // TODO: free memory
            // write the traffic flows from routed trips and free memory
            //writeAndClearTrafficFlows(year, networkFull);
            //System.gc();


            // assemble home location health exposure data
            // Day.values() runs monday to sunday, so the weekdays reuse the loaded thursday data
            for(Day day : Day.values()){
                loadLocationData(getHealthDataDay(day));
                calculatePersonHealthExposuresAtHome(day);
            }
            clearLinkData();
            clearLocationData();

            // normalize person-level home-travel-activity exposure
            calculatePersonHealthExposureMetrics(year);


        }
    }

    @Override
    public void endSimulation() {
    }

    public void checkAccumulatedRisksByModeDayHour(Network network,
                                                   Day day,
                                                   HealthDataContainerImpl dataContainer,
                                                   Map<Day, Map<String, Map<Id<Link>, Map<Integer, Integer>>>> trafficFlowsByDayModeLinkHour) {
        // Define modes to loop over
        List<String> modes = Arrays.asList("car", "bike", "walk");

        //
        Day dayForHealthData = weekdays.contains(day)
                ? Day.thursday
                : day;

        // Loop over each hour (0 to 23)
        for (String mode : modes) {
            // Loop over each mode
            double zeroFlowRisk = 0.0;
            double nonZeroFlowRisk = 0.0;
            int zeroFlowCount = 0;
            int nonZeroFlowCount = 0;

            for (int hour = 0; hour < 24; hour++) {
                // Initialize accumulators for risks

                // Loop over all links in the MATSim network
                for (Link link : network.getLinks().values()) {

                    // Get link info for the specific day and link
                    LinkInfo linkInfo = ((HealthDataContainerImpl) dataContainer)
                            .getLinkInfoByDay(dayForHealthData)
                            .get(link.getId());

                    // Skip if linkInfo is null
                    if (linkInfo == null) {
                        continue;
                    }

                    // Get risk for the mode, hour, and link
                    double linkRisk = getLinkInjuryRisk2(mode, hour, linkInfo);

                    // Get flow for the day, mode, link, and hour
                    int flow = trafficFlowsByDayModeLinkHour
                            .getOrDefault(day, new HashMap<>())
                            .getOrDefault(mode, new HashMap<>())
                            .getOrDefault(link.getId(), new HashMap<>())
                            .getOrDefault(hour, 0);

                    // Accumulate risks based on flow for this hour
                    if (flow == 0) {
                        zeroFlowRisk += linkRisk;
                        zeroFlowCount++;
                    } else {
                        nonZeroFlowRisk += linkRisk;
                        nonZeroFlowCount++;
                    }
                }
            }

            // Print results for the current mode and hour
            System.out.println("Analysis for day: " + day + ", mode: " + mode);
            System.out.println("Links with Zero Flow:");
            System.out.printf("  Total Risk: %.4f, Number of Links: %d, Average Risk: %.4f%n",
                    zeroFlowRisk, zeroFlowCount, zeroFlowCount > 0 ? zeroFlowRisk / zeroFlowCount : 0.0);
            System.out.println("Links with Non-Zero Flow:");
            System.out.printf("  Total Risk: %.4f, Number of Links: %d, Average Risk: %.4f%n",
                    nonZeroFlowRisk, nonZeroFlowCount, nonZeroFlowCount > 0 ? nonZeroFlowRisk / nonZeroFlowCount : 0.0);
            System.out.println(); // Empty line for readability
        }
    }

    private void RunLinkToPersonInjuryRisks(Network network) {
        logger.warn("Updating person-based risks");

        for (Person person : dataContainer.getHouseholdDataManager().getPersons()) {
            PersonHealthMCR personHealth = (PersonHealthMCR) person;
            List<VisitedLink> visitedLinks = personHealth.getVisitedLinks();
            if (visitedLinks == null || visitedLinks.isEmpty()) {
                //logger.warn("Person " + person.getId() + " has no paths");
                continue;
            }

            // Map<Day, Map<String, Double>> risksByDayMode = new HashMap<>();

            for (VisitedLink visit : visitedLinks) {
                Link link = network.getLinks().get(visit.linkId); // TODO: this will be the active network :/
                if (link == null) {
                    //logger.warn("Link " + visit.linkId + " not found in network for person " + person.getId());
                    continue;
                }

                /*
                Mode modeForRisk;
                switch (visit.mode) {
                    case "car":
                        modeForRisk = Mode.autoDriver;
                        break;
                    case "bike":
                        modeForRisk = Mode.bicycle;
                        break;
                    case "walk":
                        modeForRisk = Mode.walk;
                        break;
                    case "pt":
                        modeForRisk = Mode.pt;
                        break;
                    default:
                        throw new RuntimeException("Undefined mode " + visit.mode);
                }

                 */


                int flow = trafficFlowsByDayModeLinkHour.getOrDefault(visit.day, new HashMap<>())
                        .getOrDefault(visit.mode, new HashMap<>())
                        .getOrDefault(visit.linkId, new HashMap<>())
                        .getOrDefault(visit.hour, 0);

                // TODO: get thursday for weekdays
                LinkInfo linkInfo;
                double linkRisk = 0.0, linkRiskPerPerson=0.0;

                if((!visit.day.equals(Day.saturday)) && (!visit.day.equals(Day.sunday))){
                    linkInfo = ((HealthDataContainerImpl) dataContainer).getLinkInfoByDay(Day.thursday).get(visit.linkId);
                    linkRisk = getLinkInjuryRisk2(visit.mode, visit.hour, linkInfo);
                    linkRisk = linkRisk/5;
                    linkRiskPerPerson = flow > 0 ? linkRisk / flow : 0.0;
                }else{
                    linkInfo = ((HealthDataContainerImpl) dataContainer).getLinkInfoByDay(visit.day).get(visit.linkId);
                    linkRisk = getLinkInjuryRisk2(visit.mode, visit.hour, linkInfo);
                    /*
                    if(linkRisk > 0){
                        logger.warn("Risk positive !!!");
                    }

                     */
                    linkRiskPerPerson = flow > 0 ? linkRisk / flow : 0.0;
                }

                /*
                risksByDayMode.computeIfAbsent(visit.day, k -> new HashMap<>())
                        .merge(visit.mode, riskPerTrip, Double::sum);

                 */

                // Age/gender interactions
                //
                int agePerson = person.getAge();
                Gender genderPerson = person.getGender();

                double AgeGenderRR=1.;
                //AgeGenderRR = getCasualtyRR_byAge_Gender(genderPerson, agePerson, mapToModeEnum(visit.mode));
                linkRiskPerPerson = linkRiskPerPerson * AgeGenderRR;



                switch(visit.mode){
                    case "car":
                        personHealth.updateWeeklyAccidentRisks(Map.of("severeFatalInjuryCar", linkRiskPerPerson));
                        break;
                    case "bike":
                        personHealth.updateWeeklyAccidentRisks(Map.of("severeFatalInjuryBike", linkRiskPerPerson));
                        break;
                    case "walk":
                        personHealth.updateWeeklyAccidentRisks(Map.of("severeFatalInjuryWalk", linkRiskPerPerson));
                        break;
                    default:
                        throw new RuntimeException("Undefined mode " + visit.mode);
                }
            }

            // Store aggregated risks in PersonHealthMCR (implementation-specific)
            /*
            for (Map.Entry<Day, Map<String, Double>> dayEntry : risksByDayMode.entrySet()) {
                Day day = dayEntry.getKey();
                for (Map.Entry<String, Double> modeEntry : dayEntry.getValue().entrySet()) {
                    String mode = modeEntry.getKey();
                    double risk = modeEntry.getValue();
                    personHealth.updateWeeklyAccidentRisks(Map.of(mode, (float) risk));
                }
            }

             */

            /*
            if(((PersonHealthMCR) person).getWeeklyAccidentRisk("severeFatalInjuryCar") > 0){
                logger.warn("Person " + person.getId() + " has weekly accident risks by car");
            }
            if(((PersonHealthMCR) person).getWeeklyAccidentRisk("severeFatalInjuryWalk") > 0){
                logger.warn("Person " + person.getId() + " has weekly accident risks by walk");
            }
            if(((PersonHealthMCR) person).getWeeklyAccidentRisk("severeFatalInjuryBike") > 0){
                logger.warn("Person " + person.getId() + " has weekly accident risks by bike");
            }

             */

            // Remove visited links after being used for calculation
            personHealth.getVisitedLinks().clear();
        }
    }

    public Mode mapToModeEnum(String modeStr) {
        if (modeStr == null) {
            logger.warn("Null mode string provided");
            return null; // or throw an exception
        }

        switch (modeStr.toLowerCase()) {
            case "car":
                return Mode.autoDriver;
            case "bike":
                return Mode.bicycle;
            case "walk":
                return Mode.walk;
            default:
                logger.warn("Unknown mode string: " + modeStr);
                return null; // or throw an exception
        }
    }

    private String getAdjustedModeName(Mode mode) {
        switch (mode) {
            case autoDriver:
            case autoPassenger:
                return "car";
            case bicycle:
                return "bike";
            case walk:
                return "walk";
            case pt:
                return "pt";
            default:
                throw new RuntimeException("Undefined mode " + mode);
        }
    }

    private void initializeTrafficFlows() {
        String[] modeAdjustedNames = {"car", "bike", "walk"};
        for (Day day : Day.values()) {
            Map<String, Map<Id<Link>, Map<Integer, Integer>>> modeMap = new ConcurrentHashMap<>();
            for (String modeName : modeAdjustedNames) {
                modeMap.put(modeName, new ConcurrentHashMap<>());
            }
            trafficFlowsByDayModeLinkHour.put(day, modeMap);
        }
    }

    /*
    private void writeAndClearTrafficFlows(int year, Network network) {
        for (String modeAdjusted : Set.of("car", "walk", "bike")) {
            for (Day day : Day.values()) {
                writeTrafficFlowsToCSV(year, day, modeAdjusted, network);
                trafficFlowsByDayModeLinkHour.get(day).remove(modeAdjusted);
            }
        }
    }

     */

    private void writeAndClearTrafficFlows(int year, Network network, Day day) {
        for (String modeAdjusted : Set.of("car", "walk", "bike")) {
            writeTrafficFlowsToCSV(year, day, modeAdjusted, network);
            trafficFlowsByDayModeLinkHour.get(day).remove(modeAdjusted);
        }
        trafficFlowsByDayModeLinkHour.remove(day); // Clear entire day
        System.gc();
    }

    private void writeTrafficFlowsToCSV(int year, Day day, String mode, Network network) {
        String outputDirectory = properties.main.baseDirectory + "scenOutput/" + properties.main.scenarioName + "/" + year + "/";
        String filePath = outputDirectory + "traffic_flows_" + day + "_" + mode + ".csv";

        try (java.io.FileWriter writer = new java.io.FileWriter(filePath)) {
            // Write CSV header
            writer.write("linkId,hour,count\n");

            // Get the flow data for the current day and mode
            Map<Id<Link>, Map<Integer, Integer>> linkFlows = trafficFlowsByDayModeLinkHour.getOrDefault(day, new HashMap<>()).getOrDefault(mode, new HashMap<>());

            // Iterate through links and hours
            for (Map.Entry<Id<Link>, Map<Integer, Integer>> linkEntry : linkFlows.entrySet()) {
                Id<Link> linkId = linkEntry.getKey();
                Link link = network.getLinks().get(linkId);
                if (link == null) {
                    logger.warn("Link " + linkId + " not found in network.");
                    continue;
                }

                // Write flow counts for each hour
                for (Map.Entry<Integer, Integer> hourEntry : linkEntry.getValue().entrySet()) {
                    int hour = hourEntry.getKey();
                    int count = hourEntry.getValue();
                    writer.write(String.format("%s,%d,%d\n",
                            linkId.toString(), hour, count));
                }
            }

            logger.info("Wrote traffic flows to " + filePath);
        } catch (java.io.IOException e) {
            logger.error("Failed to write traffic flows CSV: " + filePath, e);
        }
    }

    private Day getHealthDataDay(Day day) {
        return weekdays.contains(day) ? Day.thursday : day;
    }

    // link concentration and noise data, read only if a different day than the loaded one is needed
    private void loadLinkData(Day day) {
        if (day.equals(loadedLinkDataDay)) {
            return;
        }
        // the readers add up values, so the data of the previously loaded day has to be cleared first
        clearLinkData();
        replyLinkInfoFromFile(day);
        loadedLinkDataDay = day;
    }

    // activity location concentration and noise data, read only if a different day than the loaded one is needed
    private void loadLocationData(Day day) {
        if (day.equals(loadedLocationDataDay)) {
            return;
        }
        clearLocationData();
        replyActivityLocationInfoFromFile(day);
        loadedLocationDataDay = day;
        System.gc();
    }

    private void clearLinkData() {
        ((DataContainerHealth) dataContainer).getLinkInfo().values().forEach(LinkInfo::reset);
        loadedLinkDataDay = null;
    }

    private void clearLocationData() {
        ((DataContainerHealth) dataContainer).getActivityLocations().values().forEach(ActivityLocation::reset);
        loadedLocationDataDay = null;
    }

    private void replyLinkInfoFromFile(Day day) {
        String outputDirectory = properties.main.baseDirectory + "scenOutput/" + properties.main.scenarioName + "/";

        new LinkInfoReader().readConcentrationData(((DataContainerHealth)dataContainer), outputDirectory + "linkConcentration_" + day + ".csv");

        //we produced concentration from bus vehicle source at link level, currently it is static over days and scenarios.
        //So add this as an additional concentration to link
        new LinkInfoReader().readConcentrationData(((DataContainerHealth)dataContainer), properties.healthData.busLinkConcentration);

        new LinkInfoReader().readNoiseLevelData(((DataContainerHealth)dataContainer), outputDirectory + "matsim/" + latestMatsimYear, day);

        logger.info("Initialized Link Info for " + ((DataContainerHealth) dataContainer).getLinkInfo().size() + " links ");
        // todo: I need to initialize the link info for link-based injury risks by accidentType
    }

    private void replyActivityLocationInfoFromFile(Day day) {
        String outputDirectory = properties.main.baseDirectory + "scenOutput/" + properties.main.scenarioName + "/";

        ActivityLocationInfoReader reader = new ActivityLocationInfoReader();
        reader.readConcentrationData(((DataContainerHealth)dataContainer), outputDirectory + "locationConcentration_" + day + ".csv");

        //we produced concentration from bus vehicle source at location level, currently it is static over days and scenarios.
        //So add this as an additional concentration to activity location
        reader.readConcentrationData(((DataContainerHealth)dataContainer), properties.healthData.busLocationConcentration);

        reader.readNoiseLevelData(((DataContainerHealth)dataContainer), outputDirectory + "matsim/" + latestMatsimYear + "/" + day +  "/car/noise-analysis/immissions/");
    }

    private void healthDataAssembler(int year, Day day, Mode mode) {
        logger.info("Updating health data for year " + year + "|day: " + day + "|mode: " + mode + ".");

        final String outputDirectoryRoot = properties.main.baseDirectory + "scenOutput/"
                + properties.main.scenarioName + "/matsim/" + latestMatsimYear;

        // the network is read once and shared by all days and modes; each call gets a fresh scenario,
        // because vehicle types and config modules are added to it per mode
        scenario = ScenarioUtils.createMutableScenario(initialMatsimConfig);
        if (network == null) {
            ScenarioUtils.loadScenario(scenario);
            network = scenario.getNetwork();
        } else {
            scenario.setNetwork(network);
            new MatsimVehicleReader(scenario.getVehicles()).readURL(
                    ConfigGroup.getInputFileURL(initialMatsimConfig.getContext(), initialMatsimConfig.vehicles().getVehiclesFile()));
        }

        if (mode.equals(Mode.walk) || mode.equals(Mode.bicycle)) {
            if (activeNetwork == null) {
                activeNetwork = extractModeSpecificNetwork(network, new HashSet<>(Arrays.asList(TransportMode.bike, TransportMode.walk)));
            }
            scenario.setNetwork(activeNetwork);
        }

        scenario.getConfig().routing().setRoutingRandomness(0);
        scenario.getConfig().controller().setOutputDirectory(outputDirectoryRoot);

        //TODO: currently we don't have decent pt simulation. so pt trips has no actual routes.
        // Simple approach is used to roughly calculate exposures while pt (access, egress and bus-part) exposure. rail part is ignored
        if(mode.equals(Mode.pt)){
            calculateTripHealthIndicatorPt(new ArrayList<>(mitoTrips.values()), day, mode);
        }else{
            calculateTripHealthIndicator(new ArrayList<>(mitoTrips.values()), day, mode);
        }
    }

    private void calculateTripHealthIndicatorPt(ArrayList<Trip> trips, Day day, Mode mode) {
        logger.info("Updating trip health data for mode " + mode + ", day " + day);

        logger.info("Using" + Runtime.getRuntime().availableProcessors() + "available processors." );

        final int partitionSize = (int) ((double) trips.size() / Runtime.getRuntime().availableProcessors()) + 1;
        //final int partitionSize = (int) ((double) trips.size() / 28) + 1;
        Iterable<List<Trip>> partitions = Iterables.partition(trips, partitionSize);

        // ConcurrentExecutor<Void> executor = ConcurrentExecutor.fixedPoolService(Math.min(Runtime.getRuntime().availableProcessors(), 28));
        ConcurrentExecutor<Void> executor = ConcurrentExecutor.fixedPoolService(Runtime.getRuntime().availableProcessors());

        AtomicInteger counter = new AtomicInteger();
        logger.info("Partition Size: " + partitionSize);

        AtomicInteger NO_PATH_TRIP = new AtomicInteger();

        for (final List<Trip> partition : partitions) {
            executor.addTaskToQueue(() -> {
                try {
                    int id = counter.incrementAndGet();
                    int counterr = 0;
                    for (Trip trip : partition) {

                        if(LongMath.isPowerOfTwo(counterr)) {
                            logger.info(counterr + " in " + id);
                        }

                        Person siloPerson = dataContainer.getHouseholdDataManager().getPersonFromId(trip.getPerson());
                        MitoGender gender = MitoGender.valueOf(siloPerson.getGender().toString());
                        int age = Math.min(siloPerson.getAge(),100);
                        double walkSpeed = ((DataContainerHealth)dataContainer).getAvgSpeeds().get(Mode.walk).get(gender).get(age);

                        Zone originZone = dataContainer.getGeoData().getZones().get(trip.getTripOriginZone());
                        Zone destinationZone = dataContainer.getGeoData().getZones().get(trip.getTripDestinationZone());

                        double accessTime_s = dataContainer.getTravelTimes().getTravelTime(originZone,destinationZone,3600 * 8, "ptAccess");
                        double egressTime_s = dataContainer.getTravelTimes().getTravelTime(originZone,destinationZone,3600 * 8, "ptEgress");
                        double totalTravelTime_s = dataContainer.getTravelTimes().getTravelTime(originZone,destinationZone,3600 * 8, "ptTotalTravelTime");
                        double totalInVehicleTime_s = (totalTravelTime_s - accessTime_s - egressTime_s);
                        double busInVehicleTime_s =  totalInVehicleTime_s * dataContainer.getTravelTimes().getTravelTime(originZone,destinationZone,3600 * 8, "ptBusTimeShare");
                        double railInVehicleTime_s = totalInVehicleTime_s - busInVehicleTime_s;

                        if(Double.isInfinite(accessTime_s) || Double.isInfinite(egressTime_s)||Double.isInfinite(totalTravelTime_s)){
                            NO_PATH_TRIP.incrementAndGet();
                            continue;
                        }
                        // update access egress time based on person's walk speed;
                        // default beeline walk speed in MATSim is 3.0 km/h.
                        // it returns beeline distance. apply detour factor 1.2
                        accessTime_s = (accessTime_s * (3.0 / 3.6) * 1.2) / walkSpeed;
                        egressTime_s = (egressTime_s * (3.0 / 3.6) * 1.2) / walkSpeed;

                        int departureTimeInSeconds = trip.getDepartureTimeInMinutes() * 60;
                        processPtLegExposures(trip, Mode.walk, accessTime_s * walkSpeed, accessTime_s, departureTimeInSeconds);
                        if (busInVehicleTime_s > 0) {
                            processPtLegExposures(trip, Mode.bus,  -1, busInVehicleTime_s, departureTimeInSeconds + accessTime_s);
                        }

                        // rail/train part currently no exposure processed, but need to add up travel time and fill up hour occupied array
                        // currently we don't have dedicated pt simulation. so we don't know when bus/rail leg happens. we simply assume bus always happens first, then rail
                        if (railInVehicleTime_s > 0) {
                            processPtLegExposures(trip, Mode.train,  -1, railInVehicleTime_s, departureTimeInSeconds + accessTime_s + busInVehicleTime_s);
                        }

                        processPtLegExposures(trip, Mode.walk, egressTime_s * walkSpeed, egressTime_s, departureTimeInSeconds + accessTime_s + totalInVehicleTime_s);

                        if(trip.isHomeBased()) {
                            calculateActivityExposures(trip);
                            //TODO: trip.getDepartureReturnInMinutes() is calculated based on pt time from skim matrix.
                            // for now it is fine to use trip.getDepartureReturnInMinutes(), because we don't simulate pt, we also use skim matrix for health exposure calculation
                            // later, when we have matsim pt simulation, the departure time of return trip needs to be updated according to simulation outcome. - qin' May 2026
                            int returnDepartureTimeInSeconds = trip.getDepartureReturnInMinutes()*60;


                            //Note that: the current pt skim matrix has been well-validated, it is not near symmetrical,
                            // which leads to issues of some return trips having extreme longer pt travel time compared to their outbound trip
                            // to tackle this issue with a simple approach, we just force the pt skim matrix to be symmetrical
                            accessTime_s = dataContainer.getTravelTimes().getTravelTime(originZone,destinationZone,3600 * 8, "ptAccess");
                            egressTime_s = dataContainer.getTravelTimes().getTravelTime(originZone,destinationZone,3600 * 8, "ptEgress");
                            totalTravelTime_s = dataContainer.getTravelTimes().getTravelTime(originZone,destinationZone,3600 * 8, "ptTotalTravelTime");
                            totalInVehicleTime_s = (totalTravelTime_s - accessTime_s - egressTime_s);
                            busInVehicleTime_s =  totalInVehicleTime_s * dataContainer.getTravelTimes().getTravelTime(originZone,destinationZone,3600 * 8, "ptBusTimeShare");

                            if(Double.isInfinite(totalTravelTime_s)||Double.isInfinite(accessTime_s) || Double.isInfinite(egressTime_s)){
                                NO_PATH_TRIP.incrementAndGet();
                                continue;
                            }
                            // update access egress time based on person's walk speed;
                            // default beeline walk speed in MATSim is 3.0 km/h.
                            // it returns beeline distance. apply detour factor 1.2
                            accessTime_s = (accessTime_s * (3.0 / 3.6) * 1.2) / walkSpeed;
                            egressTime_s = (egressTime_s * (3.0 / 3.6) * 1.2) / walkSpeed;

                            processPtLegExposures(trip, Mode.walk, accessTime_s * walkSpeed, accessTime_s, returnDepartureTimeInSeconds);
                            if (busInVehicleTime_s > 0) {
                                processPtLegExposures(trip, Mode.bus,  -1, busInVehicleTime_s, returnDepartureTimeInSeconds + accessTime_s);
                            }

                            // rail/train part currently no exposure processed, but need to add up travel time
                            // rail/train part currently no exposure processed, but need to add up travel time and fill up hour occupied array
                            // currently we don't have dedicated pt simulation. so we don't know when bus/rail leg happens. we simply assume bus always happens first, then rail
                            if (railInVehicleTime_s > 0) {
                                processPtLegExposures(trip, Mode.train,  -1, railInVehicleTime_s, returnDepartureTimeInSeconds + accessTime_s + busInVehicleTime_s);
                            }

                            processPtLegExposures(trip, Mode.walk, egressTime_s * walkSpeed, egressTime_s, returnDepartureTimeInSeconds + accessTime_s + totalInVehicleTime_s);

                        }

                        counterr++;
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                    logger.warn(e.getLocalizedMessage());
                    throw new RuntimeException(e);
                }
                return null;
            });
        }
        executor.execute();

        logger.info("No path trips for mode " + mode + " : " + NO_PATH_TRIP.get());
    }

    private void processPtLegExposures(Trip trip, Mode legMode, double legDist_m, double legTime_s, double startTimeInSecond) {

        double legMarginalMetHours = 0.;

        float[] legExposurePm25ByHour = new float[24*7];
        float[] legExposureNo2ByHour = new float[24*7];
        double legExposurePm25 = 0.;
        double legExposureNo2 = 0.;

        float[] hourOccupied = new float[24*7];
        float[] hourOccupiedByRail = new float[24*7];

        //Physical activity (assume access and egress walk)
        double legMarginalMet = PhysicalActivity.getMMet(legMode, legDist_m, legTime_s, null);
        legMarginalMetHours = legMarginalMet * legTime_s / 3600.;


        //Air Pollutant
        int dayCode = trip.getDepartureDay().getDayCode();

        double startDayHour = startTimeInSecond / 3600.;
        double endDayHour = (startTimeInSecond + legTime_s)/ 3600.;

        for(double currentDayHour = startDayHour; currentDayHour < endDayHour;) {
            if(currentDayHour >= 24){
                dayCode++;
                currentDayHour = currentDayHour - 24;
                endDayHour = endDayHour - 24;
            }

            int exactDayHour = (int) currentDayHour;
            int nextDayHour = exactDayHour + 1;
            double durationInThisHour = Math.min(endDayHour, nextDayHour) - currentDayHour;

            int exactWeekHour = exactDayHour + 24 * dayCode;

            if(exactWeekHour > 167){
            	exactWeekHour %= 168; //wrap hours past Sunday back to Monday
            }

            hourOccupied[exactWeekHour] += (float) durationInThisHour;

            if (legMode.equals(Mode.train)){
                hourOccupiedByRail[exactWeekHour] += (float) durationInThisHour;
                currentDayHour = nextDayHour;
                continue;
            }

            double legPartExposurePm25 = PollutionExposure.getLinkExposurePm25_newexp(legMode, properties.get().healthData.DEFAULT_ROAD_TRAFFIC_INCREMENTAL_PM25, durationInThisHour * 3600, legMarginalMet, "none", "none", 1);
            double legPartExposureNo2 = PollutionExposure.getLinkExposureNo2_newexp(legMode, properties.get().healthData.DEFAULT_ROAD_TRAFFIC_INCREMENTAL_NO2, durationInThisHour * 3600, legMarginalMet, "none", "none", 1);

            legExposurePm25ByHour[exactWeekHour] += legPartExposurePm25;
            legExposureNo2ByHour[exactWeekHour] += legPartExposureNo2;

            legExposurePm25 += legPartExposurePm25;
            legExposureNo2 += legPartExposureNo2;

            currentDayHour = nextDayHour;
        }

        trip.updateMatsimTravelTime(legTime_s);
        trip.updateMarginalMetHours(legMarginalMetHours);
        trip.updateTravelExposureMap(Map.of(
                "pm2.5", (float) legExposurePm25,
                "no2", (float) legExposureNo2
        ));

        PersonHealth siloPerson = ((PersonHealth)dataContainer.getHouseholdDataManager().getPersonFromId(trip.getPerson()));
        siloPerson.updateWeeklyTravelSeconds((float) legTime_s);
        siloPerson.updateWeeklyMarginalMetHours(legMode, (float) legMarginalMetHours);
        ((PersonHealthMCR) siloPerson).updateWeeklyPollutionExposuresByHour(PersonHealthMCR.EXPOSURE_TRAVEL, Map.of(
                "pm2.5", legExposurePm25ByHour,
                "no2", legExposureNo2ByHour
        ));
        siloPerson.updateWeeklyTravelActivityHourOccupied(hourOccupied);
        siloPerson.updateWeeklyHourOccupiedByTransit(hourOccupied);
        siloPerson.updateWeeklyHourOccupiedByRail(hourOccupiedByRail);
    }

    private void calculateTripHealthIndicator(List<Trip> trips, Day day, Mode mode) {
        logger.info("Updating trip health data for mode " + mode + ", day " + day);
        logger.info("Using" + Runtime.getRuntime().availableProcessors() + "available processors." );

        //final int partitionSize = (int) ((double) trips.size() / Runtime.getRuntime().availableProcessors()) + 1;
        final int partitionSize = (int) ((double) trips.size() / Math.min(Runtime.getRuntime().availableProcessors(), 14)) + 1;
        Iterable<List<Trip>> partitions = Iterables.partition(trips, partitionSize);

        TravelTime travelTime;
        TravelDisutility travelDisutility;

        EnumMap<Mode, EnumMap<MitoGender, Map<Integer,Double>>> allSpeeds = ((DataContainerHealth)dataContainer).getAvgSpeeds();
        VehiclesFactory fac = VehicleUtils.getFactory();

        switch (mode){
            case autoDriver:
            case autoPassenger:
                // car driver and passenger, and all weekdays (thursday events) share the travel times of one events file
                if (!day.equals(carTravelTimeDay)) {
                    String eventsFile = scenario.getConfig().controller().getOutputDirectory() + "/" + day + "/car/" + latestMatsimYear + ".output_events.xml.gz";
                    carTravelTime = TravelTimeUtils.createTravelTimesFromEvents(scenario.getNetwork(), scenario.getConfig(), eventsFile);
                    carTravelTimeDay = day;
                }
                travelTime = carTravelTime;
                travelDisutility = ControlerDefaults.createDefaultTravelDisutilityFactory(scenario).createTravelDisutility(travelTime);
                break;
            case walk:
                WalkConfigGroup walkConfigGroup = new WalkConfigGroup();
                fillConfigWithWalkStandardValue(walkConfigGroup);
                //without remove, throw run time exception "Module xx exists already".
                scenario.getConfig().removeModule("walk");
                scenario.getConfig().addModule(walkConfigGroup);
                // set vehicles
                for(MitoGender gender : MitoGender.values()) {
                    for(int age = 0 ; age <= 100 ; age++) {
                        VehicleType walk = fac.createVehicleType(Id.create(TransportMode.walk + gender + age, VehicleType.class));
                        walk.setMaximumVelocity(allSpeeds.get(Mode.walk).get(gender).get(age));
                        walk.setNetworkMode(TransportMode.walk);
                        walk.setPcuEquivalents(0.);
                        scenario.getVehicles().addVehicleType(walk);
                    }
                }
                travelTime = new WalkTravelTime(new WalkLinkSpeedCalculatorImpl(scenario.getConfig()));
                travelDisutility = new ActiveDisutilityPrecalc(scenario.getNetwork(),walkConfigGroup,travelTime);
                break;
            case bicycle:
                BicycleConfigGroup bicycleConfigGroup = new BicycleConfigGroup();
                fillConfigWithBikeStandardValue(bicycleConfigGroup);
                scenario.getConfig().removeModule("bike");
                scenario.getConfig().addModule(bicycleConfigGroup);
                // set vehicles
                for(MitoGender gender : MitoGender.values()) {
                    for(int age = 0 ; age <= 100 ; age++) {
                        VehicleType bicycle = fac.createVehicleType(Id.create(TransportMode.bike + gender + age, VehicleType.class));
                        bicycle.setMaximumVelocity(allSpeeds.get(Mode.bicycle).get(gender).get(age));
                        bicycle.setNetworkMode(TransportMode.bike);
                        bicycle.setPcuEquivalents(0.);
                        scenario.getVehicles().addVehicleType(bicycle);
                    }
                }
                // Create the precomp factor provider once
                BicycleLinkSpeedCalculatorPrecomp factorProvider = new BicycleLinkSpeedCalculatorPrecomp(scenario.getConfig());

                // Create the travel time calculator using precomputation
                travelTime = new BicycleTravelTimePreComp(scenario.getNetwork(), factorProvider);
                //travelTime = new BicycleTravelTime(new BicycleLinkSpeedCalculatorImpl(scenario.getConfig()));
                travelDisutility = new ActiveDisutilityPrecalc(scenario.getNetwork(),bicycleConfigGroup,travelTime);
                break;
            default:
                travelTime = null;
                travelDisutility = null;
                logger.error("No travel time/disutility for mode: " + mode);
        }

        // ConcurrentExecutor.fixedPoolService(Math.min(Runtime.getRuntime().availableProcessors(), 14));
        //ConcurrentExecutor<Void> executor = ConcurrentExecutor.fixedPoolService(Runtime.getRuntime().availableProcessors());
        ConcurrentExecutor<Void> executor = ConcurrentExecutor.fixedPoolService(Math.min(Runtime.getRuntime().availableProcessors(), 14));
        AtomicInteger counter = new AtomicInteger();
        logger.info("Partition Size: " + partitionSize);
        AtomicInteger NO_PATH_TRIP = new AtomicInteger();


        for (final List<Trip> partition : partitions) {

            //
            long start = System.nanoTime();
            LeastCostPathCalculator pathCalculator = new SpeedyALTFactory().createPathCalculator(scenario.getNetwork(), travelDisutility, travelTime);
            long end = System.nanoTime();
            logger.info("Router initialization time: " + (end - start) / 1e9 + " seconds");
            PopulationFactory factory = PopulationUtils.getFactory();

            executor.addTaskToQueue(() -> {
                try {

                    int id = counter.incrementAndGet();
                    int counterr = 0;
                    for (Trip trip : partition) {

                        if(LongMath.isPowerOfTwo(counterr)) {
                            logger.info(counterr + " in " + id);
                        }

                        Node originNode = NetworkUtils.getNearestNode(scenario.getNetwork(), trip.getTripOrigin());
                        Node destinationNode = NetworkUtils.getNearestNode(scenario.getNetwork(), trip.getTripDestination());

                        // Calculate exposures for outbound path
                        int outboundDepartureTimeInSeconds = trip.getDepartureTimeInMinutes()*60;

                        // Create person and vehicle for each person (i.e., trip) for active traveller
                        Vehicle vehicle = null;
                        org.matsim.api.core.v01.population.Person person = null;
                        if(mode.equals(Mode.walk)||mode.equals(Mode.bicycle)) {
                            Person siloPerson = dataContainer.getHouseholdDataManager().getPersonFromId(trip.getPerson());
                            MitoGender gender = MitoGender.valueOf(siloPerson.getGender().toString());
                            int age = siloPerson.getAge();

                            person = factory.createPerson(Id.createPersonId(trip.getId()));
                            person.getAttributes().putAttribute("purpose",trip.getTripPurpose());
                            person.getAttributes().putAttribute("sex",gender.toString());
                            person.getAttributes().putAttribute("age",age);


                            Id<Vehicle> vehicleId = Id.createVehicleId(person.getId().toString());
                            String key = (mode.equals(Mode.walk)? TransportMode.walk : TransportMode.bike) + gender + age;
                            VehicleType vehicleType = scenario.getVehicles().getVehicleTypes().get(Id.create(key, VehicleType.class));
                            vehicle = fac.createVehicle(vehicleId,vehicleType);
                        }

                        LeastCostPathCalculator.Path outboundPath = pathCalculator.calcLeastCostPath(originNode, destinationNode, outboundDepartureTimeInSeconds, person, vehicle);
                        if(outboundPath == null){
                            logger.warn("trip id: " + trip.getId() + ", trip depart time: " + trip.getDepartureTimeInMinutes() +
                                    "origin coord: [" + trip.getTripOrigin().getX() + "," + trip.getTripOrigin().getY() + "], " +
                                    "dest coord: [" + trip.getTripDestination().getX() + "," + trip.getTripDestination().getY() + "], " +
                                    "origin node: " + originNode + ", dest node: " + destinationNode);
                            NO_PATH_TRIP.getAndIncrement();
                        } else {
                                calculatePathExposures(trip,outboundPath,outboundDepartureTimeInSeconds,travelTime, vehicle);
                        }

                        // Calculate exposures for activity & return trip (home-based trips only)
                        // TODO: exposure for activity of non-home-based trips and RRT, currently we do not know their activity duration, so it is not calculated
                        if(trip.isHomeBased()) {
                            calculateActivityExposures(trip);
                            int returnDepartureTimeInSeconds = trip.getDepartureReturnInMinutes()*60;
                            LeastCostPathCalculator.Path returnPath = pathCalculator.calcLeastCostPath(destinationNode, originNode,returnDepartureTimeInSeconds,person,vehicle);
                            if(returnPath == null){
                                logger.warn("trip id: " + trip.getId() + ", trip depart time: " + trip.getDepartureTimeInMinutes() +
                                        "origin coord: [" + trip.getTripOrigin().getX() + "," + trip.getTripOrigin().getY() + "], " +
                                        "dest coord: [" +  trip.getTripDestination().getX() + "," + trip.getTripDestination().getY() + "], " +
                                        "origin node: " + originNode + ", dest node: " + destinationNode);
                                NO_PATH_TRIP.getAndIncrement();
                            } else {
                                calculatePathExposures(trip,returnPath,returnDepartureTimeInSeconds,travelTime, vehicle);
                            }
                        }

                        counterr++;
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                    logger.warn(e.getLocalizedMessage());
                    throw new RuntimeException(e);
                }
                return null;
            });

            //partition.clear();
            //System.gc();
        }
        executor.execute();

        logger.info("No path trips for mode " + mode + " : " + NO_PATH_TRIP.get());

    }

    private void calculatePathExposures(Trip trip, LeastCostPathCalculator.Path path, int departureTimeInSecond, TravelTime travelTime, Vehicle vehicle) {

        Mode mode = trip.getTripMode();

        double pathLength = 0;
        double pathTime = 0;
        double pathMarginalMetHours = 0;

        float[] pathExposurePm25ByHour = new float[24*7];
        float[] pathExposureNo2ByHour = new float[24*7];
        float[] pathExposureNoiseByHour = new float[24*7];
        double pathExposurePm25 = 0.;
        double pathExposureNo2 = 0.;
        double pathExposureNoise = 0.;

        double pathExposureGreen = 0.;

        // Injury variables
        // Munich
        double pathSevereInjuryRisk = 0;
        double pathFatalityRisk = 0;

        // Manchester
        double pathInjuryRisk = 0.0;
        Day currentDay; // by default
        if(trip.getDepartureDay().equals(Day.saturday) || trip.getDepartureDay().equals(Day.sunday)){
            currentDay = trip.getDepartureDay();
        }else{
            currentDay = Day.thursday;
        }

        float[] hourOccupied = new float[24*7];

        List<VisitedLink> visitedLinksPath = new ArrayList<>();

        for(Link link : path.links) {
            double enterTimeInSecond = (double) departureTimeInSecond + pathTime;

            // Update counts for traffic flows estimation
            int hour = (int) (enterTimeInSecond / 3600) % 24;
            String modeAdjusted = getAdjustedModeName(mode);
            trafficFlowsByDayModeLinkHour.get(trip.getDepartureDay())
                    .get(modeAdjusted)
                    .computeIfAbsent(link.getId(), k -> new ConcurrentHashMap<>())
                    .merge(hour, 1, Integer::sum);

            double linkLength = link.getLength();
            double linkTime = travelTime.getLinkTravelTime(link,enterTimeInSecond,null,vehicle);

            // Munich
            double linkSevereInjuryRisk = 0.;
            double linkFatalityRisk = 0.;

            // Manchester
            double linkInjuryRisk = 0.;

            double linkMarginalMetHour = 0.;
            double linkExposureGreen = 0.;
            double linkExposurePm25 = 0.;
            double linkExposureNo2 = 0.;
            double linkExposureNoise = 0.;

            LinkInfo linkInfo = ((DataContainerHealth)dataContainer).getLinkInfo().get(link.getId());

            // INJURY
            //double[] severeFatalRisk = getLinkSevereFatalInjuryRisk(mode, (int) (enterTimeInSecond / 3600.), linkInfo);
            //linkSevereInjuryRisk = severeFatalRisk[0];
            //linkFatalityRisk = severeFatalRisk[1];
            LinkInfo linkInfoByDay = ((HealthDataContainerImpl) dataContainer).getLinkInfoByDay(currentDay).get(link.getId());

            // PHYSICAL ACTIVITY
            double linkMarginalMet = PhysicalActivity.getMMet(mode, linkLength, linkTime, link);
            linkMarginalMetHour = linkMarginalMet * linkTime / 3600.;

            // NDVI
            linkExposureGreen = linkInfo.getNdvi() * linkTime / 3600.;

            if(linkInfo!=null) {

                int dayCode = trip.getDepartureDay().getDayCode();
                double startDayHour = enterTimeInSecond / 3600.;
                double endDayHour = (enterTimeInSecond + linkTime)/ 3600.;

                for(double currentDayHour = startDayHour; currentDayHour < endDayHour;) {
                    //check if start hour is already next day, it could be that trip starts at 23:30, after travelling (e.g. 40 mins), activity start time is next day
                    //the limitation is already we move it to next day, the AP and noise data is still retrived from the current day. because to save memory, we handle trips day by day and only retrive AP noise data of the corresponding day
                    //so it might slightly overestimate the personal exposure, if we use weekday for (next day) saturday
                    if(currentDayHour >= 24){
                        dayCode++;
                        currentDayHour = currentDayHour - 24;
                        endDayHour = endDayHour - 24;
                    }

                    int exactDayHour = (int) currentDayHour;
                    int nextDayHour = exactDayHour + 1;
                    double durationInThisHour = Math.min(endDayHour, nextDayHour) - currentDayHour;

                    int exactWeekHour = exactDayHour + 24 * dayCode;

                    if(exactWeekHour > 167){
                    	exactWeekHour %= 168; //wrap hours past Sunday back to Monday
                    }

                    hourOccupied[exactWeekHour] += (float) durationInThisHour;

                    // AIR POLLUTION
                    double linkConcentrationPm25 = linkInfo.getExposure2Pollutant2TimeBin().getOrDefault(Pollutant.PM2_5,new OpenIntFloatHashMap()).get(exactDayHour) +
                            linkInfo.getExposure2Pollutant2TimeBin().getOrDefault(Pollutant.PM2_5_non_exhaust,new OpenIntFloatHashMap()).get(exactDayHour);
                    double linkConcentrationNo2 = linkInfo.getExposure2Pollutant2TimeBin().getOrDefault(Pollutant.NO2,new OpenIntFloatHashMap()).get(exactDayHour);

                    String linkCycleWay = (String) link.getAttributes().getAttribute("cycleway");
                    String linkCycleOsm = (String) link.getAttributes().getAttribute("cycleosm");
                    int linkCarAllowed = link.getAllowedModes().contains("car") ? 1 : 0;

                    linkExposurePm25 = PollutionExposure.getLinkExposurePm25_newexp(mode, linkConcentrationPm25, durationInThisHour * 3600, linkMarginalMet, linkCycleWay, linkCycleOsm, linkCarAllowed);
                    linkExposureNo2 =PollutionExposure.getLinkExposureNo2_newexp(mode, linkConcentrationNo2, durationInThisHour * 3600, linkMarginalMet, linkCycleWay, linkCycleOsm, linkCarAllowed);

                    pathExposurePm25ByHour[exactWeekHour] += linkExposurePm25;
                    pathExposureNo2ByHour[exactWeekHour] += linkExposureNo2;

                    //TODO: bike/walk-only link has no noise emission (noise produced on that link). currently we assume 0 noise level while travelling on those links.
                    // Later, we can do geo-spatialling and associate these link to nearest car link? or Instead of using noise emission, we consider each link as noise receivers and do proper noise exposure
                    if(!linkInfo.getNoiseLevel2TimeBin().isEmpty()){
                        linkExposureNoise = linkInfo.getNoiseLevel2TimeBin().get(exactDayHour) * durationInThisHour;
                        pathExposureNoiseByHour[exactWeekHour] += linkExposureNoise;
                    }

                    pathExposurePm25 += linkExposurePm25;
                    pathExposureNo2 += linkExposureNo2;
                    pathExposureNoise += linkExposureNoise;

                    currentDayHour = nextDayHour;
                }

            } else{
                logger.warn("No link info found for link id " + link.getId());
            }

            pathLength += linkLength;
            pathTime += linkTime;

            // INJURIES
            visitedLinksPath.add(new VisitedLink(link.getId(), (int) enterTimeInSecond/3600, trip.getDepartureDay(), modeAdjusted));

            if(linkInfoByDay != null) {
                // Injuries
                // pathSevereInjuryRisk += linkSevereInjuryRisk - (pathSevereInjuryRisk * linkSevereInjuryRisk);
                // pathFatalityRisk += linkFatalityRisk - (pathFatalityRisk * linkFatalityRisk);

                //
                if (weekdays.contains(trip.getDepartureDay())){
                    linkInjuryRisk = getLinkInjuryRisk(mode, (int) enterTimeInSecond, linkInfoByDay)/5;
                } else {
                    linkInjuryRisk = getLinkInjuryRisk(mode, (int) enterTimeInSecond, linkInfoByDay);
                }

                //
                int agePerson = dataContainer.getHouseholdDataManager().getPersonFromId(trip.getPerson()).getAge();
                Gender genderPerson = dataContainer.getHouseholdDataManager().getPersonFromId(trip.getPerson()).getGender();

                double AgeGenderRR = 1.;
                AgeGenderRR = getCasualtyRR_byAge_Gender(genderPerson, agePerson, trip.getTripMode());
                //pathInjuryRisk *= (1 - linkInjuryRisk * AgeGenderRR);
                pathInjuryRisk += (linkInjuryRisk * AgeGenderRR);
            }

            pathMarginalMetHours += linkMarginalMetHour;
            pathExposureGreen += linkExposureGreen;
        }

        trip.updateMatsimTravelDistance(pathLength);
        trip.updateMatsimTravelTime(pathTime);
        trip.updateMatsimLinkCount(path.links.size());

        trip.updateMarginalMetHours(pathMarginalMetHours);

        /*
        trip.updateTravelRiskMap(Map.of(
                "severeInjury", (float) pathSevereInjuryRisk,
                "fatality", (float) pathFatalityRisk
        ));

         */

        // Manchester
        //pathInjuryRisk = 1- pathInjuryRisk;

        /*
        if(pathInjuryRisk > 1.){ // safe check
            pathInjuryRisk = 1.;
        }
         */

        trip.updateTravelRiskMap(Map.of("severeFatalInjury", (float) 0));

        trip.updateTravelExposureMap(Map.of(
                "pm2.5", (float) pathExposurePm25,
                "no2", (float) pathExposureNo2
        ));
        trip.updateTravelNoiseExposure(pathExposureNoise);
        trip.updateTravelNdviExposure(pathExposureGreen);

        PersonHealth siloPerson = ((PersonHealth)dataContainer.getHouseholdDataManager().getPersonFromId(trip.getPerson()));
        siloPerson.updateWeeklyTravelSeconds((float) pathTime);

        /*
        siloPerson.updateWeeklyAccidentRisks(Map.of(
                "severeInjury", (float) pathSevereInjuryRisk,
                "fatality", (float) pathFatalityRisk));

         */


        // Injuries
        ((PersonHealthMCR) siloPerson).addVisitedLinks(visitedLinksPath);
        visitedLinksPath.clear();
        //logger.warn("Number of visited links is " + visitedLinksPath.size() + " to person " + siloPerson.getId() + " by mode " + mode);
        // siloPerson.updateWeeklyAccidentRisks(Map.of("severeFatalInjury", (float) pathInjuryRisk));

        /*
        switch(mode){
            case autoDriver:
            case autoPassenger:
                siloPerson.updateWeeklyAccidentRisks(Map.of("severeFatalInjuryCar", (float) pathInjuryRisk));
                break;
            case bicycle:
                siloPerson.updateWeeklyAccidentRisks(Map.of("severeFatalInjuryBike", (float) pathInjuryRisk));
                break;
            case walk:
                siloPerson.updateWeeklyAccidentRisks(Map.of("severeFatalInjuryWalk", (float) pathInjuryRisk));
                break;
            default:
                throw new RuntimeException("Undefined mode " + mode);
        }
         */

        siloPerson.updateWeeklyMarginalMetHours(trip.getTripMode(), (float) pathMarginalMetHours);
        ((PersonHealthMCR) siloPerson).updateWeeklyPollutionExposuresByHour(PersonHealthMCR.EXPOSURE_TRAVEL, Map.of(
                "pm2.5", pathExposurePm25ByHour,
                "no2", pathExposureNo2ByHour
        ));
        siloPerson.updateWeeklyNoiseExposuresByHour(pathExposureNoiseByHour);
        siloPerson.updateWeeklyGreenExposures((float) pathExposureGreen);
        siloPerson.updateWeeklyTravelActivityHourOccupied(hourOccupied);
    }

    /**
     * Retrieves the relative risk of casualty for a given gender, age, and transportation mode.
     *
     * @param gender The gender of the individual
     * @param age The age of the individual (will be clamped to 0-100)
     * @param mode The trip mode
     * @return The relative risk as a double value
     * @throws IllegalArgumentException if gender or mode is null
     */

    double getCasualtyRR_byAge_Gender(Gender gender, int age, Mode mode) {
        // Parameter validation
        if (gender == null || mode == null) {
            throw new IllegalArgumentException("Gender and mode cannot be null");
        }

        // Determine mode string
        String modeStr;
        switch (mode) {
            case autoDriver:
            case autoPassenger:
                modeStr = "Driver";
                break;
            case bicycle:
                modeStr = "Cycle";
                break;
            case walk:
                modeStr = "Walk";
                break;
            default:
                logger.warn("Impossible to compute injury relative risk for mode " + mode);
                return 1.0; // Consider if this is the appropriate default
        }

        // Determine age group
        String ageGroup;
        if (age < 17) {
            ageGroup = "< 17";
        } else if (age <= 20) {
            ageGroup = "17-20";
        } else if (age <= 29) {
            ageGroup = "21-29";
        } else if (age <= 39) {
            ageGroup = "30-39";
        } else if (age <= 49) {
            ageGroup = "40-49";
        } else if (age <= 59) {
            ageGroup = "50-59";
        } else if (age <= 69) {
            ageGroup = "60-69";
        } else {
            ageGroup = "70+";
        }

        // Safely retrieve the value
        try {
            return ((HealthDataContainerImpl) dataContainer)
                    .getHealthInjuryRRdata()
                    .get(modeStr)
                    .get(gender)
                    .get(ageGroup)
                    .rr;
        } catch (NullPointerException e) {
            logger.error("Missing data for mode: " + modeStr + ", gender: " + gender + ", age: " + age, e);
            return 1.0; // Or consider throwing an exception
        }
    }

    private void calculateActivityExposures(Trip trip) {
        float[] hourOccupied = new float[24*7];
        float[] activityExposurePM25ByHour = new float[24*7];
        float[] activityExposureNo2ByHour = new float[24*7];
        float[] activityNoiseExposureByHour = new float[24*7];
        double activityGreenExposure = 0.;
        double activityExposurePM25 = 0.;
        double activityExposureNo2 = 0.;
        double activityNoiseExposure = 0.;

        double activityDurationInMinutes = trip.getActivityDuration();

        int dayCode = trip.getDepartureDay().getDayCode();
        double startDayHour = (trip.getDepartureTimeInMinutes() + trip.getMatsimTravelTime()/60.) / 60.;
        double endDayHour = (startDayHour + activityDurationInMinutes/60.);


        PersonHealth siloPerson =  ((PersonHealth)dataContainer.getHouseholdDataManager().getPersonFromId(trip.getPerson()));
        double sportweekmMETh =  siloPerson.getWeeklyMarginalMetHoursSport();


        for(double currentDayHour = startDayHour; currentDayHour < endDayHour;) {
            //check if start hour is already next day, it could be that trip starts at 23:30, after travelling (e.g. 40 mins), activity start time is next day
            if(currentDayHour >= 24){
                dayCode++;
                currentDayHour = currentDayHour - 24;
                endDayHour = endDayHour - 24;
            }
            int exactDayHour = (int) currentDayHour;
            int nextDayHour = exactDayHour + 1;
            double durationInThisHour = Math.min(endDayHour, nextDayHour) - currentDayHour;

            int exactWeekHour = exactDayHour + 24 * dayCode;

            if(exactWeekHour > 167){
            	exactWeekHour %= 168; //wrap hours past Sunday back to Monday
            }
            hourOccupied[exactWeekHour] += (float) durationInThisHour;

            String rpId = getReceiverPointId(trip.getTripDestinationType(), trip.getTripDestinationMicroId());
            ActivityLocation activityLocation = ((DataContainerHealth)dataContainer).getActivityLocations().get(rpId);

            // todo: I found that new dwellings have no receiver points when we run simulations longitudinally, and given that the AP model is not run everytime
            // take the nearest receiver point and assign it ??

            /*double distMeasured = 1000000000.0;
            double currentMeasured = 0.0;

            for(Map.Entry<String, ActivityLocation> entry : ((DataContainerHealth) dataContainer).getActivityLocations().entrySet()){
                Coord coordDest = trip.getTripDestination();
                Coordinate coordRP = entry.getValue().getCoordinate();
                currentMeasured = NetworkUtils.getEuclideanDistance(coordDest.getX(), coordDest.getY(), coordRP.getX(), coordRP.getY());
                if(currentMeasured < distMeasured) {
                    distMeasured = currentMeasured;
                    rpId = entry.getValue().getLocationId();
                }
                // todo: compare coordinate, and take the nearest
            }*/

            if(activityLocation != null) {

                //Air pollutant
                double locationIncrementalPM25 = activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.PM2_5).get(exactDayHour)+
                        activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.PM2_5_non_exhaust).get(exactDayHour);
                double locationIncrementalNO2 = activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.NO2).get(exactDayHour);

                // Corin paper implementation
                // double exposurePM25 = PollutionExposure.getActivityExposurePm25(durationInThisHour * 60, locationIncrementalPM25);
                // double exposureNo2 = PollutionExposure.getActivityExposureNo2(durationInThisHour * 60, locationIncrementalNO2);

                // new ventilation
                double exposurePM25 = PollutionExposure.getActivityExposurePm25_newvent(durationInThisHour * 60, sportweekmMETh, locationIncrementalPM25);
                double exposureNo2 = PollutionExposure.getActivityExposureNo2_newvent(durationInThisHour * 60, sportweekmMETh, locationIncrementalNO2);
                activityExposurePM25ByHour[exactWeekHour] += (float) exposurePM25;
                activityExposureNo2ByHour[exactWeekHour] += (float) exposureNo2;
                activityExposurePM25 += exposurePM25;
                activityExposureNo2 += exposureNo2;

                // Noise level
                if(!activityLocation.getNoiseLevel2TimeBin().isEmpty()){
                    double noiseExposure = activityLocation.getNoiseLevel2TimeBin().get(exactDayHour) * durationInThisHour;
                    activityNoiseExposureByHour[exactWeekHour] += (float) noiseExposure;
                    activityNoiseExposure += noiseExposure;
                }

                //Green ndvi
                //TODO: should we eliminate ndvi exposure in night?
                activityGreenExposure += activityLocation.getNdvi() * durationInThisHour;

            }
            /*else{
                logger.warn("No receiver point info found for rpId: " + rpId + " tripId: " + trip.getTripId());
            }*/

            currentDayHour = nextDayHour;
        }

        trip.updateDepartureReturnInMinutes((int)(endDayHour*60));
        trip.setActivityExposureMap(Map.of(
                "pm2.5", (float) activityExposurePM25,
                "no2", (float) activityExposureNo2
        ));
        trip.setActivityNoiseExposure(activityNoiseExposure);
        trip.setActivityNdviExposure(activityGreenExposure);

        siloPerson.updateWeeklyActivityMinutes((float) activityDurationInMinutes);
        siloPerson.updateWeeklyTravelActivityHourOccupied(hourOccupied);
        ((PersonHealthMCR) siloPerson).updateWeeklyActivityHourOccupied(hourOccupied);
        ((PersonHealthMCR) siloPerson).updateWeeklyPollutionExposuresByHour(PersonHealthMCR.EXPOSURE_ACTIVITY, Map.of(
                "pm2.5", activityExposurePM25ByHour,
                "no2", activityExposureNo2ByHour
        ));
        siloPerson.updateWeeklyNoiseExposuresByHour(activityNoiseExposureByHour);
        siloPerson.updateWeeklyGreenExposures((float) activityGreenExposure);

    }

    private void calculatePersonHealthExposuresAtHome(Day day) {
        for(Person person : dataContainer.getHouseholdDataManager().getPersons()) {

            double minutesAtHome = 0.;
            float[] exposurePM25 = new float[24*7];
            float[] exposureNo2 = new float[24*7];
            float[] exposureNoise = new float[24*7];
            double ndviExposure = 0.;

            float[] hourOccupied = ((PersonHealth) person).getWeeklyTravelActivityHourOccupied();
            double homeConcentrationPM25 = 0.;
            double homeConcentrationNo2 = 0.;
            float homeConcentrationHours = 0.f;
            // noise and NDVI if the person were at home the entire week
            double homeNoiseEnergyDen = 0.;
            double homeNoiseEnergyNight = 0.;
            float homeNightHours = 0.f;
            double homeNdvi = 0.;

            String rpId = ("dd" + person.getHousehold().getDwellingId());
            ActivityLocation activityLocation = ((DataContainerHealth)dataContainer).getActivityLocations().get(rpId);

            for(int dayHour = 0; dayHour < 24; dayHour++) {
                int weekHour = dayHour + 24 * day.getDayCode();
                float remainingHour = 1.f - hourOccupied[weekHour];
                minutesAtHome += remainingHour * 60;

                if(activityLocation != null) {
                    //Air pollutant
                    double locationIncrementalPM25 = activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.PM2_5).get(dayHour)+
                            activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.PM2_5_non_exhaust).get(dayHour);
                    double locationIncrementalNO2 = activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.NO2).get(dayHour);

                    // home benchmark for the normalisation: concentration at home in every hour, with ventilation = 1
                    homeConcentrationPM25 += properties.healthData.BACKGROUND_PM25 + locationIncrementalPM25;
                    homeConcentrationNo2 += properties.healthData.BACKGROUND_NO2 + locationIncrementalNO2;
                    homeConcentrationHours += 1.f;

                    // noise and NDVI at home in every hour, also when the person is away
                    double homeNoiseLevel = activityLocation.getNoiseLevel2TimeBin().isEmpty() ? 0. : activityLocation.getNoiseLevel2TimeBin().get(dayHour);
                    homeNoiseEnergyDen += NoiseMetrics.getHourlyNoiseLevel(dayHour, homeNoiseLevel);
                    if (dayHour < 7 || dayHour >= 23) {
                        homeNoiseEnergyNight += NoiseMetrics.getHourlyNoiseEnergy(homeNoiseLevel);
                        homeNightHours += 1.f;
                    }
                    homeNdvi += activityLocation.getNdvi();

                    if (remainingHour <= 0.) {
                        continue;
                    }

                    // Corin paper implementation
                    // exposurePM25[weekHour] = (float) PollutionExposure.getHomeExposurePm25(remainingHour * 60, dayHour, locationIncrementalPM25);
                    // exposureNo2[weekHour] = (float) PollutionExposure.getHomeExposureNo2(remainingHour * 60, dayHour, locationIncrementalNO2);

                    // new ventilation
                    exposurePM25[weekHour] = (float) PollutionExposure.getHomeExposurePm25_newvent(remainingHour * 60, dayHour, locationIncrementalPM25);
                    exposureNo2[weekHour] = (float) PollutionExposure.getHomeExposureNo2_newvent(remainingHour * 60, dayHour, locationIncrementalNO2);
                    // Noise level
                    if(!activityLocation.getNoiseLevel2TimeBin().isEmpty()){
                        exposureNoise[weekHour] = activityLocation.getNoiseLevel2TimeBin().get(dayHour) * remainingHour;
                    }

                    // Green ndvi
                    ndviExposure += activityLocation.getNdvi() * remainingHour;
                }else{
                    //logger.warn("No receiver point info found for rpId: " + rpId + " personId: " + person.getId());
                }
            }


            ((PersonHealth) person).updateWeeklyHomeMinutes((float) minutesAtHome);
            ((PersonHealthMCR) person).updateWeeklyPollutionExposuresByHour(PersonHealthMCR.EXPOSURE_HOME, Map.of(
                    "pm2.5", exposurePM25,
                    "no2", exposureNo2
            ));
            ((PersonHealthMCR) person).updateWeeklyHomeConcentration(Map.of(
                    "pm2.5", homeConcentrationPM25,
                    "no2", homeConcentrationNo2
            ), homeConcentrationHours);
            ((PersonHealthMCR) person).updateWeeklyHomeNoiseNdvi(homeNoiseEnergyDen, homeNoiseEnergyNight, homeNdvi,
                    homeConcentrationHours, homeNightHours);
            ((PersonHealth) person).updateWeeklyNoiseExposuresByHour(exposureNoise);
            ((PersonHealth) person).updateWeeklyGreenExposures((float) ndviExposure);

        }
    }

    private void calculatePersonHealthExposureMetrics(int year) {
        List<String> airPollutants = List.of("pm2.5", "no2");
        // population sums over persons with a home benchmark, for the normalisation factor K
        double[] sumHomeConcentration = new double[airPollutants.size()];
        double[] sumVentilationWeightedExposure = new double[airPollutants.size()];
        int personsForNormalisation = 0;

        for(Person person : dataContainer.getHouseholdDataManager().getPersons()) {
            float sumActualHourForAirExposure = 0.f;
            float sumActualHourForGreenExposure = 0.f;
            float sumActualHourForNoiseExposure = 0.f;
            float sumActualHourForNoiseExposureNight = 0.f;
            // intake: concentration x ventilation rate x time, summed over the week
            double sumIntakePM25 = 0.;
            double sumIntakeNo2 = 0.;
            float sumExposureNoise = 0.f;
            float sumExposureNoiseNight = 0.f;

            Map<String, float[]> weeklyPollutionExposures = ((PersonHealth) person).getWeeklyPollutionExposures();
            float[] weeklyNoiseExposureByHour = ((PersonHealth) person).getWeeklyNoiseExposureByHour();
            float[] hourOccupied = ((PersonHealth) person).getWeeklyTravelActivityHourOccupied();
            float[] hourOccupiedByTransit = ((PersonHealth) person).getWeeklyHourOccupiedByTransit();
            float[] hourOccupiedByRail = ((PersonHealth) person).getWeeklyHourOccupiedByRail();

            // decomposition of air pollution exposure by source (travel, activity, home)
            PersonHealthMCR personMCR = (PersonHealthMCR) person;
            float[] activityHourOccupied = personMCR.getWeeklyActivityHourOccupied();
            List<String> sources = PersonHealthMCR.EXPOSURE_SOURCES;
            List<String> pollutants = airPollutants;
            // intake by source over the hours counted for the total, divided by the same hours, so the sources sum up to the total
            double[][] sumIntakeBySource = new double[sources.size()][pollutants.size()];
            // intake by source over all hours, divided by the hours spent at the source -> average while at the source
            double[][] sumIntakeBySourceAllHours = new double[sources.size()][pollutants.size()];
            double[] sumHourBySource = new double[sources.size()];

            for (int weekHour = 0;  weekHour < hourOccupied.length; weekHour++) {
                int dayHour = weekHour % 24;

                float actualHourForAirExposure = Math.max(1, hourOccupied[weekHour]) - hourOccupiedByRail[weekHour];
                sumActualHourForAirExposure += actualHourForAirExposure;

                float actualHourForGreenExposure = Math.max(1, hourOccupied[weekHour]) - hourOccupiedByTransit[weekHour];
                sumActualHourForGreenExposure += actualHourForGreenExposure;

                float actualHourForNoiseExposure = Math.max(1, hourOccupied[weekHour]) - hourOccupiedByTransit[weekHour];
                sumActualHourForNoiseExposure += actualHourForNoiseExposure;


                if (actualHourForAirExposure > 0) {
                    sumIntakePM25 += weeklyPollutionExposures.get("pm2.5")[weekHour];
                    sumIntakeNo2 += weeklyPollutionExposures.get("no2")[weekHour];
                }

                // hours by source in this hour, rail excluded from travel as for the total air exposure
                double[] hourBySource = new double[sources.size()];
                hourBySource[sources.indexOf(PersonHealthMCR.EXPOSURE_TRAVEL)] = hourOccupied[weekHour] - activityHourOccupied[weekHour] - hourOccupiedByRail[weekHour];
                hourBySource[sources.indexOf(PersonHealthMCR.EXPOSURE_ACTIVITY)] = activityHourOccupied[weekHour];
                hourBySource[sources.indexOf(PersonHealthMCR.EXPOSURE_HOME)] = Math.max(0., 1. - hourOccupied[weekHour]);

                for (int s = 0; s < sources.size(); s++) {
                    sumHourBySource[s] += hourBySource[s];
                    Map<String, float[]> sourceExposures = personMCR.getWeeklyPollutionExposuresBySource(sources.get(s));
                    for (int p = 0; p < pollutants.size(); p++) {
                        float[] sourceExposure = sourceExposures.get(pollutants.get(p));
                        if (sourceExposure == null) {
                            continue;
                        }
                        if (actualHourForAirExposure > 0) {
                            sumIntakeBySource[s][p] += sourceExposure[weekHour];
                        }
                        sumIntakeBySourceAllHours[s][p] += sourceExposure[weekHour];
                    }
                }

                if (actualHourForNoiseExposure > 0) {
                    float hourlyNoiseLevel = (float) NoiseMetrics.getHourlyNoiseLevel(dayHour, (weeklyNoiseExposureByHour[weekHour]/actualHourForNoiseExposure));
                    sumExposureNoise += hourlyNoiseLevel;

                    if (dayHour < 7  || dayHour >= 23 ){
                        sumActualHourForNoiseExposureNight += actualHourForNoiseExposure;
                        // Lnight without the +10 dB night penalty of Lden
                        sumExposureNoiseNight += (float) NoiseMetrics.getHourlyNoiseEnergy(weeklyNoiseExposureByHour[weekHour]/actualHourForNoiseExposure);
                    }
                }

                if (actualHourForNoiseExposure < 0) {
                    logger.warn("Person id: " + person.getId() + "has negative hour for noise exposure at hour: " + weekHour);
                }

                if (actualHourForAirExposure < 0) {
                    logger.warn("Person id: " + person.getId() + "has negative hour for air exposure at hour: " + weekHour);
                }
            }



            // ventilation-weighted exposure: intake per hour of exposure time. Scaled with the factor K below
            double[] ventilationWeightedExposure = {
                    sumIntakePM25 / sumActualHourForAirExposure,
                    sumIntakeNo2 / sumActualHourForAirExposure
            };
            ((PersonHealth) person).setWeeklyExposureByPollutantNormalised(
                    Map.of(
                            "pm2.5", (float) ventilationWeightedExposure[0],
                            "no2", (float) ventilationWeightedExposure[1]
                    )
            );

            for (int s = 0; s < sources.size(); s++) {
                for (int p = 0; p < pollutants.size(); p++) {
                    personMCR.setWeeklyExposureBySourceNormalised(sources.get(s), pollutants.get(p),
                            (float) (sumIntakeBySource[s][p] / sumActualHourForAirExposure));
                    // average is undefined if the person spent (almost) no time at this source, e.g. no travel
                    float average = sumHourBySource[s] > 1e-3 ? (float) (sumIntakeBySourceAllHours[s][p] / sumHourBySource[s]) : Float.NaN;
                    personMCR.setWeeklyExposureBySourceAverage(sources.get(s), pollutants.get(p), average);
                }
            }

            // persons without a home receiver point have no home benchmark and are left out of K
            boolean hasHomeBenchmark = true;
            for (int p = 0; p < pollutants.size(); p++) {
                float homeConcentration = personMCR.getWeeklyHomeConcentration(pollutants.get(p));
                if (Float.isNaN(homeConcentration) || !Double.isFinite(ventilationWeightedExposure[p])) {
                    hasHomeBenchmark = false;
                }
            }
            if (hasHomeBenchmark) {
                for (int p = 0; p < pollutants.size(); p++) {
                    sumHomeConcentration[p] += personMCR.getWeeklyHomeConcentration(pollutants.get(p));
                    sumVentilationWeightedExposure[p] += ventilationWeightedExposure[p];
                }
                personsForNormalisation++;
            }

            //
            float Lden = (float) (10 * Math.log10(sumExposureNoise / sumActualHourForNoiseExposure));
            float Lnight = (float) (10 * Math.log10(sumExposureNoiseNight / sumActualHourForNoiseExposureNight));
            ((PersonHealth) person).setWeeklyNoiseExposuresNormalised (Lden);
            ((PersonHealthMCR) person).setNoiseHighAnnoyedPercentage((float) NoiseMetrics.getHighAnnoyedPercentage(Lden));
            ((PersonHealthMCR) person).setNoiseHighSleepDisturbancePercentage((float) NoiseMetrics.getHighSleepDisturbancePercentage(Lnight));

            ((PersonHealth) person).setWeeklyGreenExposuresNormalised(((PersonHealthMCR) person).getWeeklyNdviExposure() / sumActualHourForGreenExposure);
            
            // Guard against negative weekly home time when overlapping MITO trips and activities exceed 168 hours
            if (((PersonHealthMCR) person).getWeeklyHomeMinutes() < 0.0f) {
                float overflowMinutes = -((PersonHealthMCR) person).getWeeklyHomeMinutes();
                float deductMinutes = Math.min(overflowMinutes, ((PersonHealthMCR) person).getWeeklyActivityMinutes());
                ((PersonHealthMCR) person).updateWeeklyActivityMinutes(-deductMinutes);
                ((PersonHealthMCR) person).setWeeklyHomeMinutes(0.f);
            }
        }

        normaliseAirPollutionExposure(year, airPollutants, sumHomeConcentration, sumVentilationWeightedExposure, personsForNormalisation);
    }

    /**
     * Scales the ventilation-weighted air pollution exposure with one factor K per pollutant:
     * K = mean home concentration (all hours of the week, ventilation = 1) / mean ventilation-weighted exposure.
     * K is taken from the properties (the reference run's value) if given, otherwise computed in the first exposure
     * year of this run and kept for later years. Ventilation then redistributes exposure between persons around the
     * mean home concentration, the scale of the residential exposures behind the relative risks.
     */
    private void normaliseAirPollutionExposure(int year, List<String> airPollutants, double[] sumHomeConcentration,
                                               double[] sumVentilationWeightedExposure, int personsForNormalisation) {
        Double[] kFromProperties = {properties.healthData.airNormalisationKPm25, properties.healthData.airNormalisationKNo2};
        double[] kThisRun = new double[airPollutants.size()];
        for (int p = 0; p < airPollutants.size(); p++) {
            kThisRun[p] = sumVentilationWeightedExposure[p] > 0 ? sumHomeConcentration[p] / sumVentilationWeightedExposure[p] : Double.NaN;
        }

        if (airNormalisationK == null) {
            airNormalisationK = new double[airPollutants.size()];
            for (int p = 0; p < airPollutants.size(); p++) {
                if (kFromProperties[p] != null) {
                    airNormalisationK[p] = kFromProperties[p];
                    airNormalisationKSource[p] = "properties";
                } else {
                    if (!Double.isFinite(kThisRun[p])) {
                        throw new RuntimeException("Air pollution normalisation factor K for " + airPollutants.get(p)
                                + " cannot be computed: no persons with a home benchmark and exposure.");
                    }
                    airNormalisationK[p] = kThisRun[p];
                    airNormalisationKSource[p] = "computed in " + year;
                }
            }
        }

        for (int p = 0; p < airPollutants.size(); p++) {
            logger.info("Air pollution normalisation " + airPollutants.get(p) + ": K = " + airNormalisationK[p]
                    + " (" + airNormalisationKSource[p] + "), ratio in this year = " + kThisRun[p]
                    + ", persons = " + personsForNormalisation);
        }

        for (Person person : dataContainer.getHouseholdDataManager().getPersons()) {
            PersonHealthMCR personMCR = (PersonHealthMCR) person;
            Map<String, Float> normalised = new HashMap<>();
            for (int p = 0; p < airPollutants.size(); p++) {
                String pollutant = airPollutants.get(p);
                double k = airNormalisationK[p];
                normalised.put(pollutant, (float) (personMCR.getWeeklyExposureByPollutantNormalised(pollutant) * k));
                for (String source : PersonHealthMCR.EXPOSURE_SOURCES) {
                    personMCR.setWeeklyExposureBySourceNormalised(source, pollutant,
                            (float) (personMCR.getWeeklyExposureBySourceNormalised(source, pollutant) * k));
                    personMCR.setWeeklyExposureBySourceAverage(source, pollutant,
                            (float) (personMCR.getWeeklyExposureBySourceAverage(source, pollutant) * k));
                }
            }
            personMCR.setWeeklyExposureByPollutantNormalised(normalised);
        }

        writeAirPollutionNormalisation(year, airPollutants, sumHomeConcentration, sumVentilationWeightedExposure, kThisRun, personsForNormalisation);
    }

    private void writeAirPollutionNormalisation(int year, List<String> airPollutants, double[] sumHomeConcentration,
                                                double[] sumVentilationWeightedExposure, double[] kThisRun, int personsForNormalisation) {
        Path file = Paths.get(properties.main.baseDirectory + "scenOutput/" + properties.main.scenarioName + "/" + year + "/airPollutionNormalisationK.csv");
        try {
            Files.createDirectories(file.getParent());
            try (PrintWriter pw = new PrintWriter(Files.newBufferedWriter(file))) {
                pw.println("pollutant,k,k_source,k_this_year,mean_home_concentration,mean_ventilation_weighted_exposure,persons");
                for (int p = 0; p < airPollutants.size(); p++) {
                    double n = Math.max(1, personsForNormalisation);
                    pw.println(airPollutants.get(p) + "," + airNormalisationK[p] + "," + airNormalisationKSource[p] + ","
                            + kThisRun[p] + "," + sumHomeConcentration[p] / n + "," + sumVentilationWeightedExposure[p] / n
                            + "," + personsForNormalisation);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + file, e);
        }
    }

    private String getReceiverPointId(String tripDestinationType, int tripDestinationMicroId) {
        if("household".equals(tripDestinationType)){
            int ddId = dataContainer.getHouseholdDataManager().getHouseholdFromId(tripDestinationMicroId).getDwellingId();
            return "dd" + ddId;
        }else if ("vacantDwelling".equals(tripDestinationType)){
            return "dd" + tripDestinationMicroId;
        }else if ("job".equals(tripDestinationType)){
            JobMCR job = (JobMCR)dataContainer.getJobDataManager().getJobFromId(tripDestinationMicroId);
            if(job != null) {
                if("poi".equals(job.getMicrolocationType())) {
                    return "poi" + job.getMicroBuildingId();
                }else if("zoneCentroid".equals(job.getMicrolocationType())) {
                    return "zone" + job.getMicroBuildingId();
                }
            }
        }else if ("poi".equals(tripDestinationType)){
            return "poi" + tripDestinationMicroId;
        }else if ("zoneCentroid".equals(tripDestinationType)){
            return "zone" + tripDestinationMicroId;
        }else if ("school".equals(tripDestinationType)){
            return "ss" + tripDestinationMicroId;
        }else {
            logger.warn("Unknown receiver point type: " + tripDestinationType);
        }

        return null;
    }

    private double getLinkInjuryRisk2(String mode, int time, LinkInfo linkInfo){
        double linkInjuryRisk = 0.;
        switch (mode) {
            case "car":
                linkInjuryRisk =
                        getRiskValue2(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                AccidentType.CAR_ONEWAY, time) +
                                getRiskValue2(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                        AccidentType.CAR_TWOWAY, time);
                break;
            case "bike":
                linkInjuryRisk =
                        getRiskValue2(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                AccidentType.BIKE_MAJOR, time) +
                                getRiskValue2(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                        AccidentType.BIKE_MINOR, time);
                break;
            case "walk":
                linkInjuryRisk =
                        getRiskValue2(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                AccidentType.PED, time);
                break;
            default:
                throw new RuntimeException("Undefined mode " + mode);
        }
        return linkInjuryRisk;
    }

    private double getLinkInjuryRisk(Mode mode, int time, LinkInfo linkInfo){
        double linkInjuryRisk = 0.;
        switch (mode) {
            case autoDriver:
            case autoPassenger:
                linkInjuryRisk =
                        getRiskValue(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                AccidentType.CAR_ONEWAY, time) +
                                getRiskValue(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                        AccidentType.CAR_TWOWAY, time);
                break;
            case bicycle:
                linkInjuryRisk =
                        getRiskValue(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                AccidentType.BIKE_MAJOR, time) +
                                getRiskValue(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                        AccidentType.BIKE_MINOR, time);
                break;
            case walk:
                linkInjuryRisk =
                        getRiskValue(linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime(),
                                AccidentType.PED, time);
                break;
            default:
                throw new RuntimeException("Undefined mode " + mode);
        }
        return linkInjuryRisk;
    }

    // Helper method to safely get values from OpenIntFloatHashMap
    private float getRiskValue(Map<AccidentType, OpenIntFloatHashMap> exposureMap,
                               AccidentType type, float time) {
        if (exposureMap == null) return 0f;
        OpenIntFloatHashMap timeMap = exposureMap.get(type);
        if (timeMap == null) return 0f;
        return timeMap.get((int)(time / 3600.));
    }

    private double getRiskValue2(Map<AccidentType, OpenIntFloatHashMap> exposureMap,
                               AccidentType type, int time) {
        if (exposureMap == null) return 0f;
        OpenIntFloatHashMap timeMap = exposureMap.get(type);
        if (timeMap == null) return 0f;
        return timeMap.get(time);
    }

    private double[] getLinkSevereFatalInjuryRisk(Mode mode, int hour, LinkInfo linkInfo) {
        // Munich
        double FATAL_CAR_DRIVER = 0.077;
        double FATAL_BIKECAR_BIKE = 0.024;
        double FATAL_BIKEBIKE_BIKE = 0.051;
        double FATAL_PED_PED = 0.073;

        double severeInjuryRisk;
        double fatalityRisk;
        Map<AccidentType, OpenIntFloatHashMap> exposure = linkInfo.getSevereFatalCasualityExposureByAccidentTypeByTime();

        switch (mode){
            case autoPassenger:
            case autoDriver:
                fatalityRisk = exposure.get(AccidentType.CAR).get(hour) * FATAL_CAR_DRIVER;
                severeInjuryRisk = exposure.get(AccidentType.CAR).get(hour) * (1-FATAL_CAR_DRIVER);
                break;
            case bicycle:
                fatalityRisk = exposure.get(AccidentType.BIKECAR).get(hour) * FATAL_BIKECAR_BIKE +
                        exposure.get(AccidentType.BIKEBIKE).get(hour) * FATAL_BIKEBIKE_BIKE;
                severeInjuryRisk = exposure.get(AccidentType.BIKECAR).get(hour) * (1-FATAL_BIKECAR_BIKE) +
                        exposure.get(AccidentType.BIKEBIKE).get(hour) * (1-FATAL_BIKEBIKE_BIKE);
                break;
            case walk:
                fatalityRisk = exposure.get(AccidentType.PED).get(hour) * FATAL_PED_PED;
                severeInjuryRisk = exposure.get(AccidentType.PED).get(hour) * (1-FATAL_PED_PED);
                break;
            default:
                throw new RuntimeException("Undefined mode " + mode);
        }

        return new double[]{severeInjuryRisk,fatalityRisk};
    }

    private void fillConfigWithWalkStandardValue(WalkConfigGroup walkConfigGroup) {
        // WALK ATTRIBUTES
        List<ToDoubleFunction<Link>> walkAttributes = new ArrayList<>();
        walkAttributes.add(l -> Math.max(0.,0.81 - LinkAmbience.getVgviFactor(l)));
        walkAttributes.add(l -> Math.min(1.,((double) l.getAttributes().getAttribute("speedLimitMPH")) / 50.));
        walkAttributes.add(l -> JctStress.getStressProp(l,TransportMode.walk));

        // Walk weights
        Function<org.matsim.api.core.v01.population.Person,double[]> walkWeights = p -> {
            switch ((Purpose) p.getAttributes().getAttribute("purpose")) {
                case HBW -> {
                    return new double[]{0.3307472, 0, 4.9887390};
                }
                case HBE -> {
                    return new double[]{0, 0, 1.0037846};
                }
                case HBS, HBR, HBO -> {
                    if ((int) p.getAttributes().getAttribute("age") < 15) {
                        return new double[]{0.7789561, 0.4479527 + 2.0418898, 5.8219067};
                    } else if ((int) p.getAttributes().getAttribute("age") >= 65) {
                        return new double[]{0.7789561, 0.4479527 + 0.3715017, 5.8219067};
                    } else {
                        return new double[]{0.7789561, 0.4479527, 5.8219067};
                    }
                }
                case HBA -> {
                    return new double[]{0.6908324, 0, 0};
                }
                case NHBO -> {
                    return new double[]{0, 3.4485883, 0};
                }
                default -> {
                    return null;
                }
            }
        };

        // Walk config group
        walkConfigGroup.setAttributes(walkAttributes);
        walkConfigGroup.setWeights(walkWeights);

    }

    private void fillConfigWithBikeStandardValue(BicycleConfigGroup bicycleConfigGroup) {
        // BIKE ATTRIBUTES
        List<ToDoubleFunction<Link>> bikeAttributes = new ArrayList<>();
        bikeAttributes.add(l -> Math.max(Math.min(Gradient.getGradient(l),0.5),0.));
        bikeAttributes.add(l -> LinkStress.getStress(l, TransportMode.bike));

        // Bike weights
        Function<org.matsim.api.core.v01.population.Person,double[]> bikeWeights = p -> {
            switch((Purpose) p.getAttributes().getAttribute("purpose")) {
                case HBW -> {
                    if(p.getAttributes().getAttribute("sex").equals(Gender.FEMALE)) {
                        return new double[] {35.9032908,2.3084587 + 2.7762033};
                    } else {
                        return new double[] {35.9032908,2.3084587};
                    }
                }
                case HBE -> {
                    return new double[] {0,4.3075357};
                }
                case HBS, HBR, HBO -> {
                    if((int) p.getAttributes().getAttribute("age") < 15) {
                        return new double[] {57.0135325,1.2411983 + 6.4243251};
                    } else {
                        return new double[] {57.0135325,1.2411983};
                    }
                }
                default -> {
                    return null;
                }
            }
        };

        // Bicycle config group
        bicycleConfigGroup.setAttributes(bikeAttributes);
        bicycleConfigGroup.setWeights(bikeWeights);

    }

    private Network extractModeSpecificNetwork(Network fullNetwork, Set<String> transportModes) {

        Network modeSpecificNetwork = NetworkUtils.createNetwork();

        new TransportModeNetworkFilter(fullNetwork).filter(modeSpecificNetwork, transportModes);
        NetworkUtils.runNetworkCleaner(modeSpecificNetwork);
        return modeSpecificNetwork;
    }

    public void processNdviData(Network network) {

        for(Link link : network.getLinks().values()){
            double ndvi = 0.;
            if(link.getAttributes().getAttribute("ndvi")!=null){
                ndvi = (double) link.getAttributes().getAttribute("ndvi");
            }
            ((DataContainerHealth)dataContainer).getLinkInfo().get(link.getId()).setNdvi(ndvi);
        }


        for (ActivityLocation locationInfo :  ((DataContainerHealth)dataContainer).getActivityLocations().values()){
            Link link = NetworkUtils.getNearestLink(network, CoordUtils.createCoord(locationInfo.getCoordinate()));

            if (link!=null){
                locationInfo.setNdvi((Double) link.getAttributes().getAttribute("ndvi"));
            }
        }
    }

    public void calculateHomeBasedExposureOnly(int year){
        latestMatsimYear = year;
        processNdviData(NetworkUtils.readNetwork(initialMatsimConfig.network().getInputFile()));

        //assemble person home exposure by day by hour
        for(Day day : Day.values()) {
            replyActivityLocationInfoFromFile(weekdays.contains(day) ? Day.thursday : day);
            for (Person person : dataContainer.getHouseholdDataManager().getPersons()) {

                double minutesAtHome = 0.;
                float[] exposurePM25 = new float[24 * 7];
                float[] exposureNo2 = new float[24 * 7];
                float[] exposureNoise = new float[24 * 7];
                double ndviExposure = 0.;
                double homeConcentrationPM25 = 0.;
                double homeConcentrationNo2 = 0.;
                float homeConcentrationHours = 0.f;
                double homeNoiseEnergyDen = 0.;
                double homeNoiseEnergyNight = 0.;
                float homeNightHours = 0.f;

                for (int dayHour = 0; dayHour < 24; dayHour++) {
                    int weekHour = dayHour + 24 * day.getDayCode();
                    minutesAtHome += 60;

                    String rpId = ("dd" + person.getHousehold().getDwellingId());
                    ActivityLocation activityLocation = ((DataContainerHealth) dataContainer).getActivityLocations().get(rpId);


                    if (activityLocation != null) {
                        //Air pollutant
                        double locationIncrementalPM25 = activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.PM2_5).get(dayHour) +
                                activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.PM2_5_non_exhaust).get(dayHour);
                        double locationIncrementalNO2 = activityLocation.getExposure2Pollutant2TimeBin().get(Pollutant.NO2).get(dayHour);

                        // home-based exposure without ventilation (ventilation = 1): the concentration at home in this hour
                        exposurePM25[weekHour] = (float) (properties.healthData.BACKGROUND_PM25 + locationIncrementalPM25);
                        exposureNo2[weekHour] = (float) (properties.healthData.BACKGROUND_NO2 + locationIncrementalNO2);
                        homeConcentrationPM25 += exposurePM25[weekHour];
                        homeConcentrationNo2 += exposureNo2[weekHour];
                        homeConcentrationHours += 1.f;

                        // Noise level
                        if (!activityLocation.getNoiseLevel2TimeBin().isEmpty()) {
                            exposureNoise[weekHour] = activityLocation.getNoiseLevel2TimeBin().get(dayHour);
                        }
                        homeNoiseEnergyDen += NoiseMetrics.getHourlyNoiseLevel(dayHour, exposureNoise[weekHour]);
                        if (dayHour < 7 || dayHour >= 23) {
                            homeNoiseEnergyNight += NoiseMetrics.getHourlyNoiseEnergy(exposureNoise[weekHour]);
                            homeNightHours += 1.f;
                        }

                        // Green ndvi
                        ndviExposure += activityLocation.getNdvi();
                    } else {
                        //logger.warn("No receiver point info found for rpId: " + rpId + " personId: " + person.getId());
                    }
                }


                ((PersonHealth) person).updateWeeklyHomeMinutes((float) minutesAtHome);
                ((PersonHealthMCR) person).updateWeeklyPollutionExposuresByHour(PersonHealthMCR.EXPOSURE_HOME, Map.of(
                        "pm2.5", exposurePM25,
                        "no2", exposureNo2
                ));
                ((PersonHealthMCR) person).updateWeeklyHomeConcentration(Map.of(
                        "pm2.5", homeConcentrationPM25,
                        "no2", homeConcentrationNo2
                ), homeConcentrationHours);
                ((PersonHealthMCR) person).updateWeeklyHomeNoiseNdvi(homeNoiseEnergyDen, homeNoiseEnergyNight, ndviExposure,
                        homeConcentrationHours, homeNightHours);
                ((PersonHealth) person).updateWeeklyNoiseExposuresByHour(exposureNoise);
                ((PersonHealth) person).updateWeeklyGreenExposures((float) ndviExposure);

            }

            ((DataContainerHealth)dataContainer).getActivityLocations().values().forEach(activityLocation -> {activityLocation.reset();});
            System.gc();
        }


        //normalized person's home exposure over a week
        for(Person person : dataContainer.getHouseholdDataManager().getPersons()) {
            float sumHour = 168.f;
            float sumNightHour = 56.f;
            float sumExposurePM25_normalized = 0.f;
            float sumExposureNo2_normalized = 0.f;
            float sumExposureNoise = 0.f;
            float sumExposureNoiseNight = 0.f;

            Map<String, float[]> weeklyPollutionExposures = ((PersonHealth) person).getWeeklyPollutionExposures();
            float[] weeklyNoiseExposureByHour = ((PersonHealth) person).getWeeklyNoiseExposureByHour();

            for (int weekHour = 0;  weekHour < 168; weekHour++) {
                int dayHour = weekHour % 24;

                // hourly concentration at home (ventilation = 1), averaged over the week
                sumExposurePM25_normalized += weeklyPollutionExposures.get("pm2.5")[weekHour];
                sumExposureNo2_normalized += weeklyPollutionExposures.get("no2")[weekHour];


                float hourlyNoiseLevel = (float) NoiseMetrics.getHourlyNoiseLevel(dayHour, (weeklyNoiseExposureByHour[weekHour]));
                sumExposureNoise += hourlyNoiseLevel;

                if (dayHour < 7  || dayHour >= 23 ){
                    // Lnight without the +10 dB night penalty of Lden
                    sumExposureNoiseNight += (float) NoiseMetrics.getHourlyNoiseEnergy(weeklyNoiseExposureByHour[weekHour]);
                }
            }



            ((PersonHealth) person).setWeeklyExposureByPollutantNormalised(
                    Map.of(
                            "pm2.5", (float) (sumExposurePM25_normalized / sumHour),
                            "no2", (float) (sumExposureNo2_normalized / sumHour)
                    )
            );

            float Lden = (float) (10 * Math.log10(sumExposureNoise / sumHour));
            float Lnight = (float) (10 * Math.log10(sumExposureNoiseNight / sumNightHour));
            ((PersonHealth) person).setWeeklyNoiseExposuresNormalised (Lden);
            ((PersonHealthMCR) person).setNoiseHighAnnoyedPercentage((float) NoiseMetrics.getHighAnnoyedPercentage(Lden));
            ((PersonHealthMCR) person).setNoiseHighSleepDisturbancePercentage((float) NoiseMetrics.getHighSleepDisturbancePercentage(Lnight));

            ((PersonHealth) person).setWeeklyGreenExposuresNormalised(((PersonHealthMCR) person).getWeeklyNdviExposure() / sumHour);
        }
    }


}
