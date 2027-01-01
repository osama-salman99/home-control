package work.osmosis.homecontrol.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.servlet.filter.OrderedFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lets the phone keep this release's stylesheets and script, so the page can paint the moment it opens.
 *
 * <p>Spring Security marks every response {@code no-store}, so each launch of the home-screen app had
 * to download the stylesheets again before the page could draw anything. iOS starts fading from the
 * launch picture to the page before that, and for those moments shows a blank, light web view: the
 * flash at start-up. The page now asks for each file with the release in its address
 * ({@code /app.css?v=v152}), and a request naming the running release may be kept for a year, since
 * that address never holds anything else. A request for any other release, or with no release, keeps
 * the {@code no-store} default, so an old page can never pin a new file under its old address.
 *
 * <p>This filter sits outside Spring Security and holds its header against
 * Security's later write.
 */
@Configuration
class StartupCacheConfig {

    /**
     * The files the page needs before it can paint, the sensor's 3D view, which the page fetches while idle on every
     * open (otherwise sent again each time, 3D library included: ~196 KB a launch), and the favicon, which the header
     * draws its logo from (otherwise asked for again on every open, twice). The floor plan is not among them: it is
     * made from the home file at start-up and never kept.
     */
    private static final Set<String> VERSIONED = Set.of("/app.css", "/brand.css", "/app.js", "/sensor-view.js", "/timeline.js", "/walk.js", "/testwalk.js", "/favicon.svg");

    /** A library whose file name carries its own version ({@code /vendor/three-0.170.0.module.min.js}): never anything else. */
    private static final Pattern SELF_VERSIONED = Pattern.compile("/vendor/[A-Za-z0-9._-]+-\\d+\\.\\d+\\.\\d+[A-Za-z0-9._-]*\\.js");

    /** Headers that decide storability, and which nothing downstream may change on these requests. */
    private static final Set<String> PINNED = Set.of("cache-control", "pragma", "expires");

    @Bean
    FilterRegistrationBean<StartupCacheFilter> startupCacheFilter() throws IOException {
        FilterRegistrationBean<StartupCacheFilter> reg =
                new FilterRegistrationBean<>(new StartupCacheFilter(runningVersion()));
        reg.setOrder(OrderedFilter.REQUEST_WRAPPER_FILTER_MAX_ORDER - 110);
        reg.addUrlPatterns("/*");
        return reg;
    }

    private static String runningVersion() throws IOException {
        try (InputStream in = StartupCacheConfig.class.getResourceAsStream("/osmosis-version")) {
            return in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
    }

    static class StartupCacheFilter extends OncePerRequestFilter {
        private final String version;

        StartupCacheFilter(String version) {
            this.version = version;
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
            String asked = request.getParameter("v");
            boolean kept = SELF_VERSIONED.matcher(request.getRequestURI()).matches()
                    || (!version.isEmpty() && version.equals(asked) && VERSIONED.contains(request.getRequestURI()));
            if (!read || !kept) {
                chain.doFilter(request, response);
                return;
            }
            response.setHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=31536000, immutable");
            chain.doFilter(request, new PinnedCacheHeaders(response));
        }
    }

    /**
     * A response that has already decided how it may be cached and will not be talked out of it, unless it turns out
     * not to be the file at all: a signed-out visitor's redirect to the sign-in page, or an error, goes back to
     * {@code no-store}. Kept for a year, that redirect would keep sending the browser to sign in for this file long
     * after it had signed in.
     */
    private static class PinnedCacheHeaders extends HttpServletResponseWrapper {
        PinnedCacheHeaders(HttpServletResponse response) {
            super(response);
        }

        private static boolean pinned(String name) {
            return name != null && PINNED.contains(name.toLowerCase(Locale.ROOT));
        }

        private void notTheFile(int status) {
            if (status < 200 || status >= 300) {
                super.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            }
        }

        @Override
        public void setStatus(int sc) {
            notTheFile(sc);
            super.setStatus(sc);
        }

        @Override
        public void sendError(int sc) throws IOException {
            notTheFile(sc);
            super.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            notTheFile(sc);
            super.sendError(sc, msg);
        }

        @Override
        public void sendRedirect(String location) throws IOException {
            notTheFile(HttpServletResponse.SC_FOUND);
            super.sendRedirect(location);
        }

        @Override
        public void sendRedirect(String location, int sc, boolean clearBuffer) throws IOException {
            notTheFile(sc);
            super.sendRedirect(location, sc, clearBuffer);
        }

        @Override
        public void setHeader(String name, String value) {
            if (!pinned(name)) {
                super.setHeader(name, value);
            }
        }

        @Override
        public void addHeader(String name, String value) {
            if (!pinned(name)) {
                super.addHeader(name, value);
            }
        }

        @Override
        public void setDateHeader(String name, long date) {
            if (!pinned(name)) {
                super.setDateHeader(name, date);
            }
        }

        @Override
        public void addDateHeader(String name, long date) {
            if (!pinned(name)) {
                super.addDateHeader(name, date);
            }
        }
    }
}
