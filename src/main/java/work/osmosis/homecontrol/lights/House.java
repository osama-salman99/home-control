package work.osmosis.homecontrol.lights;

import java.time.Instant;
import java.util.List;

/** Everything the page shows: the connection, the rooms and every bulb. */
public record House(Link link, Instant linkSince, List<Room> rooms, List<Light> lights) {

    public Light light(String name) {
        return lights.stream().filter(l -> l.name().equals(name)).findFirst().orElse(null);
    }

    public Room room(String name) {
        return rooms.stream().filter(r -> r.name().equals(name)).findFirst().orElse(null);
    }
}
