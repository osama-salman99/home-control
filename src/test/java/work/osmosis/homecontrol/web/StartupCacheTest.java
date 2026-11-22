package work.osmosis.homecontrol.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The page's stylesheets and script may be kept only when asked for under the running release; everything
 * else keeps the no-store that Spring Security writes after the filter has run.
 */
class StartupCacheTest {

    private static String cacheControl(String path, String v) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setRequestURI(path);
        if (v != null) {
            request.setParameter("v", v);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        new StartupCacheConfig.StartupCacheFilter("v152").doFilter(request, response,
                (req, res) -> ((jakarta.servlet.http.HttpServletResponse) res)
                        .setHeader("Cache-Control", "no-cache, no-store, max-age=0, must-revalidate"));
        return response.getHeader("Cache-Control");
    }

    @Test
    void theRunningReleaseIsKept() throws Exception {
        assertThat(cacheControl("/app.css", "v152")).isEqualTo("public, max-age=31536000, immutable");
        assertThat(cacheControl("/brand.css", "v152")).isEqualTo("public, max-age=31536000, immutable");
        assertThat(cacheControl("/app.js", "v152")).isEqualTo("public, max-age=31536000, immutable");
        assertThat(cacheControl("/sensor-view.js", "v152")).isEqualTo("public, max-age=31536000, immutable");
        assertThat(cacheControl("/flat.js", "v152")).isEqualTo("public, max-age=31536000, immutable");
        assertThat(cacheControl("/favicon.svg", "v152")).isEqualTo("public, max-age=31536000, immutable");
    }

    @Test
    void aLibraryNamedForItsVersionIsKept() throws Exception {
        assertThat(cacheControl("/vendor/three-0.170.0.module.min.js", null)).isEqualTo("public, max-age=31536000, immutable");
        assertThat(cacheControl("/vendor/three-LICENSE.txt", null)).contains("no-store");
        assertThat(cacheControl("/vendor/../app.js", null)).contains("no-store");
    }

    /** What the wall answers a signed-out visitor, or an error, must never be kept for a year in the file's place. */
    @Test
    void aRedirectOrErrorInsteadOfTheFileIsNotKept() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/flat.js");
        request.setRequestURI("/flat.js");
        request.setParameter("v", "v152");
        MockHttpServletResponse redirected = new MockHttpServletResponse();
        new StartupCacheConfig.StartupCacheFilter("v152").doFilter(request, redirected,
                (req, res) -> ((jakarta.servlet.http.HttpServletResponse) res)
                        .sendRedirect("https://auth.example.test/?next=x"));
        assertThat(redirected.getStatus()).isEqualTo(302);
        assertThat(redirected.getHeader("Cache-Control")).isEqualTo("no-store");

        MockHttpServletResponse missing = new MockHttpServletResponse();
        new StartupCacheConfig.StartupCacheFilter("v152").doFilter(request, missing,
                (req, res) -> ((jakarta.servlet.http.HttpServletResponse) res).sendError(404));
        assertThat(missing.getHeader("Cache-Control")).isEqualTo("no-store");

        MockHttpServletResponse denied = new MockHttpServletResponse();
        new StartupCacheConfig.StartupCacheFilter("v152").doFilter(request, denied,
                (req, res) -> ((jakarta.servlet.http.HttpServletResponse) res).setStatus(401));
        assertThat(denied.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void anythingElseKeepsNoStore() throws Exception {
        assertThat(cacheControl("/app.css", null)).contains("no-store");
        assertThat(cacheControl("/app.css", "v151")).contains("no-store");
        assertThat(cacheControl("/", "v152")).contains("no-store");
        assertThat(cacheControl("/api/rooms", "v152")).contains("no-store");
        assertThat(cacheControl("/sensor-view.js", "v151")).contains("no-store");
        assertThat(cacheControl("/flat.js", null)).contains("no-store");
        assertThat(cacheControl("/favicon.svg", null)).contains("no-store");
    }
}
