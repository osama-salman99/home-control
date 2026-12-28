package work.osmosis.homecontrol.web;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.util.HexFormat;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Tells the page whose it is, in a cookie that comes with the page itself. It draws the house it kept from last time
 * before the server has answered, and on a shared phone that may be the owner's, sensors and energy included, while a
 * guest is signed in now: the sign-in cookie is out of its reach, on purpose. Only a mark to compare with; it opens
 * nothing.
 */
@Configuration
class Whose implements WebMvcConfigurer {

    static final String COOKIE = "home-control-whose";

    static String mark(String name) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(("home-control " + name).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                Principal me = request.getUserPrincipal();
                if (me != null && request.getDispatcherType() == DispatcherType.REQUEST) {
                    response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE, mark(me.getName())).path("/")
                            .secure(request.isSecure()).sameSite("Lax").build().toString());
                }
                return true;
            }
        }).addPathPatterns("/", "/index.html");
    }
}
