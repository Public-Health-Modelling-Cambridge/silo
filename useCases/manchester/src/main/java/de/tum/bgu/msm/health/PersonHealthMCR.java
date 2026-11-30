package de.tum.bgu.msm.health;

import de.tum.bgu.msm.data.Ethnic;
import de.tum.bgu.msm.data.Mode;
import de.tum.bgu.msm.data.household.Household;
import de.tum.bgu.msm.data.person.*;
import de.tum.bgu.msm.health.data.PersonHealth;
import de.tum.bgu.msm.health.disease.Diseases;
import de.tum.bgu.msm.health.disease.HealthExposures;
import de.tum.bgu.msm.schools.PersonWithSchool;
import de.tum.bgu.msm.utils.SiloUtil;

import java.util.*;

public class PersonHealthMCR implements PersonWithSchool, PersonHealth {

    private final Person delegate;

    private int schoolType = 0;
    private int schoolPlace = 0;
    private int schoolId = -1;
    private Ethnic ethnic = null;

    private int weeklyTravelMilliseconds = 0;
    private int weeklyActivityMilliseconds = 0;
    private int weeklyHomeMilliseconds = 0;
    private float[] weeklyTravelActivityHourOccupied = new float[24*7];
    private float[] weeklyHourOccupiedByRail = new float[24*7];
    private float[] weeklyHourOccupiedByTransit = new float[24*7];

    //for exposure model
    private Map<Mode, Double> weeklyMarginalMetHours = new HashMap<>();
    private float weeklyMarginalMetHoursSport = 0.f;
    private Map<String, Double> weeklyAccidentRisks = new HashMap<>();
    private Map<String, float[]> weeklyExposureByPollutantByHour = new HashMap<>();
    private Map<String, Float> weeklyExposureByPollutantNormalised;

    // decomposition of air pollution exposure by source (travel, activity, home)
    public static final String EXPOSURE_TRAVEL = "travel";
    public static final String EXPOSURE_ACTIVITY = "activity";
    public static final String EXPOSURE_HOME = "home";
    public static final List<String> EXPOSURE_SOURCES = List.of(EXPOSURE_TRAVEL, EXPOSURE_ACTIVITY, EXPOSURE_HOME);
    private Map<String, Map<String, float[]>> weeklyExposureBySourceByPollutantByHour = new HashMap<>();
    private float[] weeklyActivityHourOccupied = new float[24*7];
    // key: source + "_" + pollutant, e.g. "travel_pm2.5"
    private Map<String, Float> weeklyExposureBySourceNormalised = new HashMap<>();
    private Map<String, Float> weeklyExposureBySourceAverage = new HashMap<>();
    // home benchmark for the air pollution normalisation: concentration at the home location in every hour of the
    // week (also when the person is away), with ventilation = 1
    private Map<String, Double> weeklyHomeConcentrationSum = new HashMap<>();
    private float weeklyHomeConcentrationHours = 0.f;
    // noise and NDVI if the person were at home the entire week
    private double weeklyHomeNoiseEnergyDen = 0.;
    private double weeklyHomeNoiseEnergyNight = 0.;
    private double weeklyHomeNdviSum = 0.;
    private float weeklyHomeHours = 0.f;
    private float weeklyHomeNightHours = 0.f;

    private float[] weeklyNoiseExposureByHour = new float[24*7];
    private float weeklyNoiseExposureNormalised;
    private float noiseHighAnnoyedPercentage = 0.f;
    private float noiseHighSleepDisturbancePercentage = 0.f;
    private float weeklyNdviExposure = 0.f;
    private float weeklyNdviExposureNormalised = 0.f;
    private List<VisitedLink> visitedLinks = new ArrayList<>();


    //for disease model
    private EnumMap<Diseases, Float> randomNumByDisease = new EnumMap<>(Diseases.class);
    private EnumMap<Diseases, Float> lastYearSurvivalRateByDisease = new EnumMap<>(Diseases.class);
    // depression remits, so a person can have several episodes: one life series of random numbers per person, one per episode
    private final Random depressionEpisodeRandom;
    private EnumMap<HealthExposures, EnumMap<Diseases, Float>> relativeRisksByDisease = new EnumMap<>(HealthExposures.class);
    private Map<Integer, List<String>> healthDiseaseTracker = new HashMap<>();
    private List<Diseases> currentDisease = new ArrayList<>();
    private Map<Diseases, Float> currentDiseaseProb = new HashMap<>();

    // Injuries
    // private InjuryStatus injuryStatus = InjuryStatus.NO_INJURY;

    public PersonHealthMCR(int id, int age,
                           Gender gender, Occupation occupation,
                           PersonRole role, int jobId,
                           int income)  {
        delegate = new PersonImpl(id, age, gender, occupation, role, jobId, income);
        //initialize random number for diseases
        for (Diseases diseases : Diseases.values()){
            randomNumByDisease.put(diseases, SiloUtil.getRandomObject().nextFloat());
        }
        // seeded from the person's first depression random number and id, so it does not draw from the SILO random object
        depressionEpisodeRandom = new Random(((long) Float.floatToIntBits(randomNumByDisease.get(Diseases.depression)) << 32) ^ id);

        //initialize survival rate for diseases
        for (Diseases diseases : Diseases.values()){
            lastYearSurvivalRateByDisease.put(diseases, 1.f);
        }
    }

    @Override
    public void setSchoolType(int schoolType) {this.schoolType = schoolType; }

    @Override
    public int getSchoolType() {return schoolType;}

    @Override
    public void setSchoolPlace(int schoolPlace) {
        this.schoolPlace = schoolPlace;
    }

    @Override
    public int getSchoolPlace() {return schoolPlace;}

    @Override
    public int getSchoolId() {
        return schoolId;
    }

    @Override
    public void setSchoolId(int schoolId) {
        this.schoolId = schoolId;
    }

    @Override
    public void setHousehold(Household householdId) {
        delegate.setHousehold(householdId);
    }

    @Override
    public Household getHousehold() {
        return delegate.getHousehold();
    }

    @Override
    public void setRole(PersonRole pr) {
        delegate.setRole(pr);
    }

    @Override
    public void birthday() {
        delegate.birthday();
    }

    @Override
    public void setIncome(int newIncome) {
        delegate.setIncome(newIncome);
    }

    @Override
    public void setWorkplace(int newWorkplace) {
        delegate.setWorkplace(newWorkplace);
    }

    @Override
    public void setOccupation(Occupation newOccupation) {
        delegate.setOccupation(newOccupation);
    }

    @Override
    public int getId() {
        return delegate.getId();
    }

    @Override
    public int getAge() {
        return delegate.getAge();
    }

    @Override
    public Gender getGender() {
        return delegate.getGender();
    }

    @Override
    public Occupation getOccupation() {
        return delegate.getOccupation();
    }

    @Override
    public int getAnnualIncome() {
        return delegate.getAnnualIncome();
    }

    @Override
    public PersonType getType() {
        return delegate.getType();
    }

    @Override
    public PersonRole getRole() {
        return delegate.getRole();
    }

    @Override
    public int getJobId() {
        return delegate.getJobId();
    }

    @Override
    public void setDriverLicense(boolean driverLicense) {
        delegate.setDriverLicense(driverLicense);
    }

    @Override
    public boolean hasDriverLicense() {
        return delegate.hasDriverLicense();
    }

    public Ethnic getEthnic() {
        return ethnic;
    }

    public void setEthnic(Ethnic ethnic) {
        this.ethnic = ethnic;
    }

    @Override
    public String toString() {
        return delegate
                +"\nSchool type               " + schoolType
                +"\nSchool place               " + schoolPlace
                +"\nSchool id    " + schoolId;
    }

    @Override
    public Optional<Object> getAttribute(String key) {
        return delegate.getAttribute(key);
    }

    @Override
    public void setAttribute(String key, Object value) {
        delegate.setAttribute(key, value);
    }

    @Override
    public synchronized void updateWeeklyTravelSeconds(float seconds) {
        weeklyTravelMilliseconds += Math.round(seconds * 1000.0f);
    }

    @Override
    public float getWeeklyTravelSeconds() {
        return weeklyTravelMilliseconds / 1000.0f;
    }

    @Override
    public synchronized void updateWeeklyActivityMinutes(float minutes) {
        weeklyActivityMilliseconds += Math.round(minutes * 60000.0f);
    }

    @Override
    public float getWeeklyActivityMinutes() {
    	return weeklyActivityMilliseconds / 60000.0f;
    }

    @Override
    public synchronized void setWeeklyHomeMinutes(float minutes) {
    	this.weeklyHomeMilliseconds = Math.round(minutes * 60000.0f);
    }

    @Override
    public synchronized void updateWeeklyHomeMinutes(float minutes) {
    	this.weeklyHomeMilliseconds += Math.round(minutes * 60000.0f);
    }

    @Override
    public float getWeeklyHomeMinutes() {
    	return weeklyHomeMilliseconds / 60000.0f;
    }

    @Override
    public float getWeeklyMarginalMetHours(Mode mode) {
        return weeklyMarginalMetHours.getOrDefault(mode, 0.0).floatValue();
    }

    @Override
    public synchronized void updateWeeklyMarginalMetHours(Mode mode, float mmetHours) {
        weeklyMarginalMetHours.put(mode, weeklyMarginalMetHours.getOrDefault(mode, 0.0) + mmetHours);
    }

    @Override
    public float getWeeklyMarginalMetHoursSport() {
        return weeklyMarginalMetHoursSport;
    }

    public synchronized void setWeeklyMarginalMetHoursSport(float weeklyMarginalMetHoursSport) {
        this.weeklyMarginalMetHoursSport = weeklyMarginalMetHoursSport;
    }

    @Override
    public Map<String, float[]> getWeeklyPollutionExposures() {
        return weeklyExposureByPollutantByHour;
    }

    @Override
    public synchronized void updateWeeklyPollutionExposuresByHour(Map<String, float[]> newExposures) {
        for (String pollutant : newExposures.keySet()) {
            if (!weeklyExposureByPollutantByHour.containsKey(pollutant)) {
                weeklyExposureByPollutantByHour.put(pollutant, newExposures.get(pollutant));
            }else {
                for(int i = 0; i< weeklyExposureByPollutantByHour.get(pollutant).length; i++) {
                    this.weeklyExposureByPollutantByHour.get(pollutant)[i] += newExposures.get(pollutant)[i];
                }
            }
        }
    }

    @Override
    public float getWeeklyExposureByPollutantNormalised(String pollutant) {
        return weeklyExposureByPollutantNormalised.get(pollutant);
    }

    @Override
    public synchronized void setWeeklyExposureByPollutantNormalised(Map<String, Float> exposureMap) {
        this.weeklyExposureByPollutantNormalised = exposureMap;
    }

    @Override
    public double getWeeklyAccidentRisk(String type) {
        return weeklyAccidentRisks.getOrDefault(type, 0.0);
    }

    @Override
    public synchronized void updateWeeklyAccidentRisks(Map<String, Double> newRisks) {
        //newRisks.forEach((k, v) -> weeklyAccidentRisks.merge(k, v, (v1, v2) -> v1 + v2 - v1*v2));
        newRisks.forEach((k, v) -> weeklyAccidentRisks.merge(k, v, (v1, v2) -> v1 + v2));
    }

    public float[] getWeeklyNoiseExposureByHour() {
        return weeklyNoiseExposureByHour;
    }

    @Override
    public synchronized void updateWeeklyNoiseExposuresByHour(float[] newExposure) {
        for(int i=0; i<newExposure.length; i++) {
            this.weeklyNoiseExposureByHour[i] += newExposure[i];
        }
    }

    @Override
    public float getWeeklyNoiseExposuresNormalised() {
        return this.weeklyNoiseExposureNormalised;
    }

    @Override
    public synchronized void setWeeklyNoiseExposuresNormalised(float noiseExposureNormalised) {
        this.weeklyNoiseExposureNormalised = noiseExposureNormalised ;
    }

    public float getWeeklyNdviExposure() {
        return weeklyNdviExposure;
    }

    @Override
    public synchronized void updateWeeklyGreenExposures(float greenExposure) {
        this.weeklyNdviExposure += greenExposure;
    }

    @Override
    public float getWeeklyGreenExposuresNormalised() {
        return this.weeklyNdviExposureNormalised;
    }

    @Override
    public synchronized void setWeeklyGreenExposuresNormalised(float greenExposureNormalised) {
        this.weeklyNdviExposureNormalised = greenExposureNormalised;
    }

    @Override
    public float[] getWeeklyTravelActivityHourOccupied() {
        return weeklyTravelActivityHourOccupied;
    }

    @Override
    public float[] getWeeklyHourOccupiedByRail() {
        return weeklyHourOccupiedByRail;
    }

    @Override
    public synchronized void updateWeeklyHourOccupiedByRail(float[] hourOccupied) {
        for(int i=0; i<hourOccupied.length; i++) {
            this.weeklyHourOccupiedByRail[i] += hourOccupied[i];
        }
    }

    @Override
    public float[] getWeeklyHourOccupiedByTransit() {
        return weeklyHourOccupiedByTransit;
    }

    @Override
    public synchronized void updateWeeklyHourOccupiedByTransit(float[] hourOccupied) {
        for(int i=0; i<hourOccupied.length; i++) {
            this.weeklyHourOccupiedByTransit[i] += hourOccupied[i];
        }
    }

    @Override
    public synchronized void updateWeeklyTravelActivityHourOccupied(float[] hourOccupied) {
        for(int i=0; i<hourOccupied.length; i++) {
            this.weeklyTravelActivityHourOccupied[i] += hourOccupied[i];
        }
    }

    public synchronized void updateWeeklyActivityHourOccupied(float[] hourOccupied) {
        for(int i=0; i<hourOccupied.length; i++) {
            this.weeklyActivityHourOccupied[i] += hourOccupied[i];
        }
    }

    public float[] getWeeklyActivityHourOccupied() {
        return weeklyActivityHourOccupied;
    }

    // adds to the total hourly exposure and to the hourly exposure of the given source (travel, activity or home)
    public synchronized void updateWeeklyPollutionExposuresByHour(String source, Map<String, float[]> newExposures) {
        updateWeeklyPollutionExposuresByHour(newExposures);
        Map<String, float[]> exposureByPollutant = weeklyExposureBySourceByPollutantByHour.computeIfAbsent(source, k -> new HashMap<>());
        for (String pollutant : newExposures.keySet()) {
            float[] newExposure = newExposures.get(pollutant);
            float[] exposure = exposureByPollutant.computeIfAbsent(pollutant, k -> new float[newExposure.length]);
            for(int i = 0; i < exposure.length; i++) {
                exposure[i] += newExposure[i];
            }
        }
    }

    public Map<String, float[]> getWeeklyPollutionExposuresBySource(String source) {
        return weeklyExposureBySourceByPollutantByHour.getOrDefault(source, Collections.emptyMap());
    }

    public synchronized void setWeeklyExposureBySourceNormalised(String source, String pollutant, float exposure) {
        weeklyExposureBySourceNormalised.put(source + "_" + pollutant, exposure);
    }

    public Float getWeeklyExposureBySourceNormalised(String source, String pollutant) {
        return weeklyExposureBySourceNormalised.get(source + "_" + pollutant);
    }

    public synchronized void setWeeklyExposureBySourceAverage(String source, String pollutant, float exposure) {
        weeklyExposureBySourceAverage.put(source + "_" + pollutant, exposure);
    }

    public Float getWeeklyExposureBySourceAverage(String source, String pollutant) {
        return weeklyExposureBySourceAverage.get(source + "_" + pollutant);
    }

    public synchronized void updateWeeklyHomeConcentration(Map<String, Double> concentrationSum, float hours) {
        concentrationSum.forEach((pollutant, sum) -> weeklyHomeConcentrationSum.merge(pollutant, sum, Double::sum));
        weeklyHomeConcentrationHours += hours;
    }

    // mean concentration at home over the hours with location data, NaN if the home has no receiver point
    public float getWeeklyHomeConcentration(String pollutant) {
        if (weeklyHomeConcentrationHours <= 0.f) {
            return Float.NaN;
        }
        return (float) (weeklyHomeConcentrationSum.getOrDefault(pollutant, 0.) / weeklyHomeConcentrationHours);
    }

    // denEnergy: hourly noise energy with the evening and night penalties of Lden, nightEnergy: without penalty, 23:00-07:00
    public synchronized void updateWeeklyHomeNoiseNdvi(double denEnergy, double nightEnergy, double ndviSum, float hours, float nightHours) {
        weeklyHomeNoiseEnergyDen += denEnergy;
        weeklyHomeNoiseEnergyNight += nightEnergy;
        weeklyHomeNdviSum += ndviSum;
        weeklyHomeHours += hours;
        weeklyHomeNightHours += nightHours;
    }

    // Lden at home over the entire week, NaN if the home has no receiver point
    public float getWeeklyHomeNoiseLden() {
        return weeklyHomeHours > 0.f ? (float) (10 * Math.log10(weeklyHomeNoiseEnergyDen / weeklyHomeHours)) : Float.NaN;
    }

    // Lnight at home over the entire week, NaN if the home has no receiver point
    public float getWeeklyHomeNoiseLnight() {
        return weeklyHomeNightHours > 0.f ? (float) (10 * Math.log10(weeklyHomeNoiseEnergyNight / weeklyHomeNightHours)) : Float.NaN;
    }

    // mean NDVI at home over the entire week, NaN if the home has no receiver point
    public float getWeeklyHomeNdvi() {
        return weeklyHomeHours > 0.f ? (float) (weeklyHomeNdviSum / weeklyHomeHours) : Float.NaN;
    }

    @Override
    public EnumMap<HealthExposures, EnumMap<Diseases, Float>> getRelativeRisksByDisease() {
        return relativeRisksByDisease;
    }

    public void setRelativeRisksByDisease(EnumMap<HealthExposures, EnumMap<Diseases, Float>> relativeRisksByDisease) {
        this.relativeRisksByDisease = relativeRisksByDisease;
    }

    public Map<Diseases, Float> getCurrentDiseaseProb() {
        return currentDiseaseProb;
    }

    public List<Diseases> getCurrentDisease() {
        return currentDisease;
    }

    public Map<Integer, List<String>> getHealthDiseaseTracker() {
        return healthDiseaseTracker;
    }

    public void resetHealthData(){
        weeklyTravelMilliseconds = 0;
        weeklyActivityMilliseconds = 0;
        weeklyHomeMilliseconds = 0;
        weeklyMarginalMetHours.clear();
        weeklyAccidentRisks.clear();
        weeklyExposureByPollutantByHour.clear();
        weeklyExposureBySourceByPollutantByHour.clear();
        Arrays.fill(weeklyActivityHourOccupied,0.f);
        weeklyExposureBySourceNormalised.clear();
        weeklyExposureBySourceAverage.clear();
        weeklyHomeConcentrationSum.clear();
        weeklyHomeConcentrationHours = 0.f;
        weeklyHomeNoiseEnergyDen = 0.;
        weeklyHomeNoiseEnergyNight = 0.;
        weeklyHomeNdviSum = 0.;
        weeklyHomeHours = 0.f;
        weeklyHomeNightHours = 0.f;
        Arrays.fill(weeklyNoiseExposureByHour,0.f);
        weeklyNdviExposure = 0.f;
        Arrays.fill(weeklyTravelActivityHourOccupied,0.f);
        Arrays.fill(weeklyHourOccupiedByRail,0.f);
        Arrays.fill(weeklyHourOccupiedByTransit,0.f);
    }

    public float getNoiseHighAnnoyedPercentage() {
        return noiseHighAnnoyedPercentage;
    }

    public void setNoiseHighAnnoyedPercentage(float noiseHighAnnoyedPercentage) {
        this.noiseHighAnnoyedPercentage = noiseHighAnnoyedPercentage;
    }

    public float getNoiseHighSleepDisturbancePercentage() {
        return noiseHighSleepDisturbancePercentage;
    }

    public void setNoiseHighSleepDisturbancePercentage(float noiseHighSleepDisturbancePercentage) {
        this.noiseHighSleepDisturbancePercentage = noiseHighSleepDisturbancePercentage;
    }

    // For injuries Manchester
    List<VisitedLink> getVisitedLinks(){
        return visitedLinks;
    }

    synchronized void addVisitedLinks(List<VisitedLink> visitedLink){
        this.visitedLinks.addAll(visitedLink);
    }

    //For Munich
    @Override
    public synchronized void updateWeeklyPollutionExposures(Map<String, Float> exposureMap) {}

    @Override
    public void setRelativeRisks(Map<String, Float> relativeRisks) {}

    @Override
    public void setAllCauseRR(Float reduce) {}

    @Override
    public float getAllCauseRR() {
        return 0;
    }

    @Override
    public float getRelativeRiskByType(String type) {
        return 0;
    }


    public EnumMap<Diseases, Float> getRandomNumByDisease() {
        return randomNumByDisease;
    }

    /** random number for the next depression episode, after remission of the previous one */
    public float nextDepressionRandomNum() {
        return depressionEpisodeRandom.nextFloat();
    }

    public EnumMap<Diseases, Float> getLastYearSurvivalRateByDisease() {
        return lastYearSurvivalRateByDisease;
    }
}
