package work.osmosis.homecontrol.notify;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The app's own address, for the link in a notification and as the push sender's contact: the setting
 * {@code home.site-url} when given, otherwise {@code https://home-control.<the site's domain>}.
 */
@Component
public class SiteAddress {

    private static volatile String url = "";

    public SiteAddress(@Value("${home.site-url:}") String site, @Value("${osmosis.auth.domain:${BASE_DOMAIN:}}") String domain) {
        url = of(site, domain);
    }

    static String of(String site, String domain) {
        String u = site != null && !site.isBlank() ? site.trim()
                : domain == null || domain.isBlank() ? "" : "https://home-control." + domain.trim();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    /** Without a trailing slash; empty when neither the address nor the domain is set. */
    public static String url() {
        return url;
    }
}
