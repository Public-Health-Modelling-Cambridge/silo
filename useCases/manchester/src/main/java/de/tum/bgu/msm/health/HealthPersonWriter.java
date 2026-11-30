package de.tum.bgu.msm.health;

import de.tum.bgu.msm.container.DataContainer;
import de.tum.bgu.msm.data.Mode;
import de.tum.bgu.msm.data.household.HouseholdDataManager;
import de.tum.bgu.msm.data.person.Person;
import de.tum.bgu.msm.health.data.DataContainerHealth;
import de.tum.bgu.msm.health.disease.Diseases;
import de.tum.bgu.msm.health.disease.HealthExposures;
import de.tum.bgu.msm.io.output.PersonWriter;
import de.tum.bgu.msm.utils.SiloUtil;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.PrintWriter;
import java.util.List;

public class HealthPersonWriter implements PersonWriter {

    private final static Logger logger = LogManager.getLogger(HealthPersonWriter.class);
    protected final DataContainer dataContainer;
    private final HouseholdDataManager householdData;

    public HealthPersonWriter(DataContainer dataContainer) {
        this.householdData = dataContainer.getHouseholdDataManager();
        this.dataContainer = dataContainer;
    }

    @Override
    public void writePersons(String path) {
    }

    private static final List<String> EXPOSURE_POLLUTANTS = List.of("pm2.5", "no2");

    private static String getPollutantLabel(String pollutant) {
        return pollutant.replace(".", "");
    }

    // NA if not calculated, e.g. persons read from an exposure file or no time spent at the source
    private static String formatExposure(Float exposure) {
        return (exposure == null || exposure.isNaN()) ? "NA" : String.valueOf(exposure);
    }

    public void writePersonExposure(String path) {

        logger.info("  Writing person exposure file to " + path);
        PrintWriter pwp = SiloUtil.openFileForSequentialWriting(path, false);
        pwp.print("id,hhid,age,gender,relationShip,occupation,driversLicense,workplace,income");
        pwp.print(",");
        pwp.print("schoolId");
        pwp.print(",");
        pwp.print("ethnicity");
        pwp.print(",");
        pwp.print("zone");
        pwp.print(",");
        pwp.print("totalTravelTime_sec");
        pwp.print(",");
        pwp.print("totalActivityTime_min");
        pwp.print(",");
        pwp.print("totalTimeAtHome_min");
        pwp.print(",");
        pwp.print("severeFatalInjuryCar"); // todo ??
        pwp.print(",");
        pwp.print("severeFatalInjuryBike"); // todo ??
        pwp.print(",");
        pwp.print("severeFatalInjuryWalk"); // todo ??
        pwp.print(",");
        /*
        pwp.print("lightInjuryRisk");
        pwp.print(",");
        pwp.print("severeInjuryRisk");
        pwp.print(",");
        pwp.print("fatalityRisk");
        pwp.print(",");

         */
        pwp.print("mmetHr_walk");
        pwp.print(",");
        pwp.print("mmetHr_cycle");
        pwp.print(",");
        pwp.print("mmetHr_otherSport");
        pwp.print(",");
        pwp.print("exposure_normalised_pm25");
        pwp.print(",");
        pwp.print("exposure_normalised_no2");
        pwp.print(",");
        pwp.print("exposure_normalised_noise_Lden");
        pwp.print(",");
        pwp.print("exposure_normalised_ndvi");
        pwp.print(",");
        pwp.print("exposure_noise_HA");
        pwp.print(",");
        pwp.print("exposure_noise_HSD");
        // decomposition of air pollution exposure by source: contribution to the normalised exposure (sums up to it)
        // and average normalised exposure while at the source
        for (String pollutant : EXPOSURE_POLLUTANTS) {
            for (String source : PersonHealthMCR.EXPOSURE_SOURCES) {
                pwp.print(",exposure_normalised_" + getPollutantLabel(pollutant) + "_" + source);
            }
        }
        for (String pollutant : EXPOSURE_POLLUTANTS) {
            for (String source : PersonHealthMCR.EXPOSURE_SOURCES) {
                pwp.print(",exposure_avg_" + getPollutantLabel(pollutant) + "_" + source);
            }
        }
        // home benchmark of the normalisation: concentration at home over all hours of the week, ventilation = 1
        for (String pollutant : EXPOSURE_POLLUTANTS) {
            pwp.print(",exposure_home_concentration_" + getPollutantLabel(pollutant));
        }
        // noise and NDVI if the person were at home the entire week
        pwp.print(",exposure_home_noise_Lden,exposure_home_noise_Lnight,exposure_home_ndvi");
        pwp.println();

        for (Person pp : householdData.getPersons()) {
            pwp.print(pp.getId());
            pwp.print(",");
            pwp.print(pp.getHousehold().getId());
            pwp.print(",");
            pwp.print(pp.getAge());
            pwp.print(",");
            pwp.print(pp.getGender().getCode());
            pwp.print(",");
            String role = pp.getRole().toString();
            pwp.print(role);
            pwp.print(",");
            pwp.print(pp.getOccupation().getCode());
            pwp.print(",");
            pwp.print(pp.hasDriverLicense());
            pwp.print(",");
            pwp.print(pp.getJobId());
            pwp.print(",");
            pwp.print(pp.getAnnualIncome());
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getSchoolId());
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getEthnic().toString());
            pwp.print(",");
            pwp.print(dataContainer.getRealEstateDataManager().getDwelling(pp.getHousehold().getDwellingId()).getZoneId());
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyTravelSeconds());
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyActivityMinutes());
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyHomeMinutes());
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyAccidentRisk("severeFatalInjuryCar"));
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyAccidentRisk("severeFatalInjuryBike"));
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyAccidentRisk("severeFatalInjuryWalk"));
            pwp.print(",");
            /*
            pwp.print(((PersonHealthMCR)pp).getWeeklyAccidentRisk("lightInjury"));
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyAccidentRisk("severeInjury"));
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyAccidentRisk("fatality"));
            pwp.print(",");

             */
            pwp.print(((PersonHealthMCR)pp).getWeeklyMarginalMetHours(Mode.walk));
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyMarginalMetHours(Mode.bicycle));
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getWeeklyMarginalMetHoursSport());
            pwp.print(",");
            pwp.print((((PersonHealthMCR) pp).getWeeklyExposureByPollutantNormalised("pm2.5")));
            pwp.print(",");
            pwp.print((((PersonHealthMCR) pp).getWeeklyExposureByPollutantNormalised("no2")));
            pwp.print(",");
            pwp.print((((PersonHealthMCR) pp).getWeeklyNoiseExposuresNormalised()));
            pwp.print(",");
            pwp.print((((PersonHealthMCR) pp).getWeeklyGreenExposuresNormalised()));
            pwp.print(",");
            pwp.print((((PersonHealthMCR) pp).getNoiseHighAnnoyedPercentage()));
            pwp.print(",");
            pwp.print((((PersonHealthMCR) pp).getNoiseHighSleepDisturbancePercentage()));
            for (String pollutant : EXPOSURE_POLLUTANTS) {
                for (String source : PersonHealthMCR.EXPOSURE_SOURCES) {
                    pwp.print(",");
                    pwp.print(formatExposure(((PersonHealthMCR) pp).getWeeklyExposureBySourceNormalised(source, pollutant)));
                }
            }
            for (String pollutant : EXPOSURE_POLLUTANTS) {
                for (String source : PersonHealthMCR.EXPOSURE_SOURCES) {
                    pwp.print(",");
                    pwp.print(formatExposure(((PersonHealthMCR) pp).getWeeklyExposureBySourceAverage(source, pollutant)));
                }
            }
            for (String pollutant : EXPOSURE_POLLUTANTS) {
                pwp.print(",");
                pwp.print(formatExposure(((PersonHealthMCR) pp).getWeeklyHomeConcentration(pollutant)));
            }
            pwp.print(",");
            pwp.print(formatExposure(((PersonHealthMCR) pp).getWeeklyHomeNoiseLden()));
            pwp.print(",");
            pwp.print(formatExposure(((PersonHealthMCR) pp).getWeeklyHomeNoiseLnight()));
            pwp.print(",");
            pwp.print(formatExposure(((PersonHealthMCR) pp).getWeeklyHomeNdvi()));
            pwp.println();
            if (pp.getId() == SiloUtil.trackPp) {
                SiloUtil.trackingFile("Writing pp " + pp.getId() + " to micro data file.");
                SiloUtil.trackWriter.println(pp.toString());
            }
        }
        pwp.close();
    }


    public void writePersonRelativeRisk(String path) {

        logger.info("  Writing person relative risk file to " + path);
        PrintWriter pwp = SiloUtil.openFileForSequentialWriting(path, false);
        pwp.print("id,hhid,age,gender,relationShip,occupation,driversLicense,workplace,income");
        pwp.print(",");
        pwp.print("schoolId");
        pwp.print(",");
        pwp.print("ethnicity");
        pwp.print(",");
        pwp.print("zone");


        for(HealthExposures exposures : HealthExposures.values()){
            for(Diseases diseases : ((DataContainerHealth)dataContainer).getDoseResponseData().get(exposures).keySet()){
                pwp.print(",");
                pwp.print("rr_" + exposures.name() + "_" + diseases.name());
            }
        }
        pwp.println();

        for (Person pp : householdData.getPersons()) {
            pwp.print(pp.getId());
            pwp.print(",");
            pwp.print(pp.getHousehold().getId());
            pwp.print(",");
            pwp.print(pp.getAge());
            pwp.print(",");
            pwp.print(pp.getGender().getCode());
            pwp.print(",\"");
            String role = pp.getRole().toString();
            pwp.print(role);
            pwp.print("\",");
            pwp.print(pp.getOccupation().getCode());
            pwp.print(",");
            pwp.print(pp.hasDriverLicense());
            pwp.print(",");
            pwp.print(pp.getJobId());
            pwp.print(",");
            pwp.print(pp.getAnnualIncome());
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getSchoolId());
            pwp.print(",");
            pwp.print(((PersonHealthMCR)pp).getEthnic().toString());
            pwp.print(",");
            pwp.print(dataContainer.getRealEstateDataManager().getDwelling(pp.getHousehold().getDwellingId()).getZoneId());

            for(HealthExposures exposures : HealthExposures.values()){
                for(Diseases diseases : ((DataContainerHealth)dataContainer).getDoseResponseData().get(exposures).keySet()){
                    pwp.print(",");
                    if(((PersonHealthMCR) pp).getRelativeRisksByDisease().get(exposures)==null){
                        pwp.print(0.);
                    }else {
                        pwp.print(((PersonHealthMCR) pp).getRelativeRisksByDisease().get(exposures).getOrDefault(diseases, 0.f));
                    }
                }
            }
            pwp.println();
            if (pp.getId() == SiloUtil.trackPp) {
                SiloUtil.trackingFile("Writing pp " + pp.getId() + " to micro data file.");
                SiloUtil.trackWriter.println(pp.toString());
            }
        }
        pwp.close();
    }
}
