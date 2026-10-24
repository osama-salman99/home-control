package work.osmosis.homecontrol;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * home-control.example.test — the lights at home, from anywhere.
 *
 * <p>The lights themselves are run by Zigbee2MQTT on the Pi at home, and keep working without this
 * app. The app only talks to the Pi's message hub (Mosquitto) through a tunnel the Pi opens to the
 * VPS, so nothing at home is reachable from the internet. It can only switch, dim and colour the
 * lights and rooms Zigbee2MQTT reports; every change is checked here before it is sent.
 */
@SpringBootApplication
@EnableScheduling
public class HomeControlApplication {
    public static void main(String[] args) {
        SpringApplication.run(HomeControlApplication.class, args);
    }
}
