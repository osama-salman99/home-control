package work.osmosis.homecontrol.web;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** The moments the sensors' recordings can hold: asking about any other is refused before a file is looked for. */
@Component
class RecordedMoments {

    /** How far ahead a phone's clock may run. */
    private static final long AHEAD_MS = 60_000;

    private final long keptMs;

    RecordedMoments(@Value("${home.sensor.record-keep-days:365}") int recordKeepDays) {
        this.keptMs = Duration.ofDays(recordKeepDays + 1L).toMillis();
    }

    void check(long at) {
        long now = System.currentTimeMillis();
        if (at < now - keptMs || at > now + AHEAD_MS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "at is a moment in the recordings, in milliseconds since 1970");
        }
    }
}
