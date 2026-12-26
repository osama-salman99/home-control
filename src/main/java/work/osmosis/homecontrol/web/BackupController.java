package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import work.osmosis.homecontrol.backup.BackupWifi;

/** The Pi's own Wi-Fi for when the internet is gone: how it is, its password, and switching it on for a try. */
@RestController
@RequiresPrivilege(Access.VIEW)
public class BackupController {

    /** @param on whether to switch it on for a try, or to end one */
    public record Request(Boolean on) {
    }

    private final BackupWifi wifi;

    public BackupController(BackupWifi wifi) {
        this.wifi = wifi;
    }

    /** The Wi-Fi, or nothing at all where there is none. */
    @GetMapping("/api/backup-wifi")
    public ResponseEntity<BackupWifi.View> wifi() {
        BackupWifi.View v = wifi.view();
        return v == null ? ResponseEntity.noContent().build() : ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(v);
    }

    /** Sent only when it is asked for, never along with anything else, and kept nowhere on the way. */
    @RequiresPrivilege(Access.EDIT)
    @GetMapping("/api/backup-wifi/password")
    public ResponseEntity<Map<String, String>> password() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("password", wifi.password()));
    }

    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/backup-wifi/try")
    public ResponseEntity<Map<String, Boolean>> attempt(@RequestBody Request request) {
        if (request.on() == null) {
            return ResponseEntity.badRequest().body(Map.of("sent", false));
        }
        wifi.attempt(request.on());
        return ResponseEntity.ok(Map.of("sent", true));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> unreachable(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", e.getMessage()));
    }
}
