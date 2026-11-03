package work.osmosis.homecontrol.reflex;

import work.osmosis.homecontrol.home.Home;

import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * Day or night at home, from where the sun stands: daytime from sunrise to sunset, as the almanac counts them
 * (the sun's top edge on the horizon, with the air's bending), so it follows the date and the length of the day.
 * The position is worked out from the time alone, good to well under a minute of sunrise. Where the home is comes
 * from the home file ({@link Home#location}); with none, the day is 07:00 to 19:00 by the home's clock.
 */
@Component
public class Sun {

    /** The sun's centre this far below the horizon is sunrise and sunset: half its width plus the air's bending. */
    static final double HORIZON = -0.833;

    /** The day by the clock, for a home with no location. */
    static final int DAY_FROM = 7, DAY_UNTIL = 19;

    private final Home.Location fixed;

    /** The sun over whatever home is in force. */
    public Sun() {
        this.fixed = null;
    }

    /** The sun over this spot, whatever the home file says (tests). */
    Sun(double latitude, double longitude) {
        this.fixed = new Home.Location(latitude, longitude);
    }

    private Home.Location location() {
        return fixed != null ? fixed : Home.get().location();
    }

    public boolean isDay(long epochMs) {
        if (location() == null) {
            int h = Instant.ofEpochMilli(epochMs).atZone(Home.zoneId()).getHour();
            return h >= DAY_FROM && h < DAY_UNTIL;
        }
        return elevation(epochMs) > HORIZON;
    }

    public boolean isDay(Instant at) {
        return isDay(at.toEpochMilli());
    }

    /** How high the sun's centre stands over the horizon, in degrees. */
    double elevation(long epochMs) {
        Home.Location at = location();
        double latitude = at.latitude(), longitude = at.longitude();
        double d = epochMs / 86_400_000.0 + 2440587.5 - 2451545.0;
        double g = Math.toRadians(357.529 + 0.98560028 * d);
        double q = 280.459 + 0.98564736 * d;
        double ecliptic = Math.toRadians(q + 1.915 * Math.sin(g) + 0.020 * Math.sin(2 * g));
        double tilt = Math.toRadians(23.439 - 0.00000036 * d);
        double ascension = Math.atan2(Math.cos(tilt) * Math.sin(ecliptic), Math.cos(ecliptic));
        double declination = Math.asin(Math.sin(tilt) * Math.sin(ecliptic));
        double siderealHours = 18.697374558 + 24.06570982441908 * d;
        double hourAngle = Math.toRadians(siderealHours * 15 + longitude) - ascension;
        double lat = Math.toRadians(latitude);
        return Math.toDegrees(Math.asin(Math.sin(lat) * Math.sin(declination)
                + Math.cos(lat) * Math.cos(declination) * Math.cos(hourAngle)));
    }
}
