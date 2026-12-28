package work.osmosis.homecontrol.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import work.osmosis.homecontrol.handover.Standby;
import work.osmosis.homecontrol.lights.LightGateway;
import work.osmosis.homecontrol.lights.Link;

/**
 * While the house moves from one copy of the app to the other, a change that still reaches the copy without it would
 * be lost: the other has read its files already. Nor can the new copy pass one on in the moment before it is
 * connected. Both ask for the change again in a second, and the page sends it again by itself.
 */
@Configuration
class Moving implements WebMvcConfigurer {

    private final Standby standby;
    private final LightGateway house;

    Moving(Standby standby, LightGateway house) {
        this.standby = standby;
        this.house = house;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
                if (!"POST".equals(request.getMethod()) || standby.active() && house.house().link() != Link.CONNECTING) {
                    return true;
                }
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                response.setHeader(HttpHeaders.RETRY_AFTER, "1");
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.getOutputStream().write("{\"error\":\"One moment, the app is updating\"}".getBytes(StandardCharsets.UTF_8));
                return false;
            }
            // A phone signing up for notifications is kept on the disk at once, by either copy.
        }).addPathPatterns("/api/**").excludePathPatterns("/api/push/**");
    }
}
