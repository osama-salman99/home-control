package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import work.osmosis.homecontrol.notify.WebPush;

/** The home-screen app signing up for notifications: it fetches the key, the phone subscribes, the page reports back. */
@RestController
@RequiresPrivilege(Access.VIEW)
public class PushController {

    private final WebPush push;

    public PushController(WebPush push) {
        this.push = push;
    }

    @GetMapping("/api/push/key")
    public Map<String, String> key() {
        return Map.of("key", push.publicKey());
    }

    /**
     * The phone's subscription as the browser gives it ({endpoint, keys: {p256dh, auth}}). Sent on every open, so a
     * phone that iOS quietly signed out comes back by itself. A new one gets a first notification at once.
     */
    @RequiresPrivilege(Access.EDIT)
    @PostMapping("/api/push/subscription")
    public Map<String, Object> subscribe(@RequestBody Map<String, Object> body) {
        String endpoint = String.valueOf(body.get("endpoint"));
        Object keys = body.get("keys");
        if (!WebPush.isPushService(endpoint) || !(keys instanceof Map<?, ?> k)
                || !(k.get("p256dh") instanceof String p256dh) || !(k.get("auth") instanceof String auth)
                || p256dh.length() > 200 || auth.length() > 100 || endpoint.length() > 1000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That is not a phone's push subscription.");
        }
        WebPush.Phone phone = new WebPush.Phone(endpoint, p256dh, auth);
        boolean sent = push.subscribe(phone)
                && push.sendTo(phone, "Home Control", "Notifications are on. You'll hear when the air needs a window opened.", "/", "welcome");
        return Map.of("subscribed", true, "sent", sent);
    }
}
