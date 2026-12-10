package work.osmosis.homecontrol.web;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;
import work.osmosis.homecontrol.home.Home;

/**
 * The home's floor plan as the page's module ({@code /flat.js}), shared by the plan at the top of the page, the
 * sensor card's small map and the 3D view, so all draw the same walls and name the same areas. Made from the home
 * file ({@link Home.Plan}); with no plan it is not there (404), and the page lists the rooms instead.
 *
 * <p>Floor metres from the plan's top-left corner: +x to the right, +z down. Not kept by the browser: a changed home file
 * shows on the next open.
 */
@RestController
class FlatScript {

    private static final MediaType JS = MediaType.parseMediaType("text/javascript;charset=UTF-8");
    private final ObjectMapper json = new ObjectMapper();

    @GetMapping("/flat.js")
    @RequiresPrivilege(Access.ANY)
    ResponseEntity<String> flat() {
        Home.Plan p = Home.get().plan();
        if (p == null) {
            return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        }
        return ResponseEntity.ok().contentType(JS).cacheControl(CacheControl.noCache()).body(script(p));
    }

    String script(Home.Plan p) {
        double[] in = p.inner();
        Map<String, Double> inner = new LinkedHashMap<>();
        inner.put("x0", in[0]);
        inner.put("z0", in[1]);
        inner.put("x1", in[2]);
        inner.put("z1", in[3]);
        Map<String, double[]> rects = Map.of(
                "LIVING_ROOM", new double[] {in[0], in[1], p.bedroomWall(), p.bedroomEnd()},
                "BEDROOM", new double[] {p.bedroomWall(), in[1], in[2], p.bedroomEnd()},
                "KITCHEN", new double[] {in[0], p.bedroomEnd(), p.bathroomWall(), in[3]});
        List<Map<String, Object>> areas = new ArrayList<>();
        for (Home.Area a : p.areas() == null ? List.<Home.Area>of() : p.areas()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.id());
            m.put("name", a.name());
            m.put("rect", rects.get(a.id()));
            m.put("at", a.at());
            m.put("icon", a.icon());
            areas.add(m);
        }
        double[] shared = p.sharedFrom() == null ? null
                : new double[] {in[0], p.sharedFrom(), p.bedroomWall(), p.bedroomEnd()};
        Home.Seen seen = p.seenThroughWall();
        StringBuilder s = new StringBuilder();
        s.append("// The home's floor plan, made from its home file. Floor metres from the top-left corner: +x to the right, +z down.\n");
        s.append("export const WIDTH = ").append(p.width()).append(", DEPTH = ").append(p.depth()).append(";\n");
        s.append("export const INNER = ").append(json.writeValueAsString(inner)).append(";\n");
        s.append("export const WALLS = ").append(json.writeValueAsString(orEmpty(p.walls()))).append(";\n");
        s.append("export const GLAZING = ").append(json.writeValueAsString(orEmpty(p.glazing()))).append(";\n");
        s.append("export const AREAS = ").append(json.writeValueAsString(areas)).append(";\n");
        s.append("export const MACHINES = ").append(json.writeValueAsString(p.machines())).append(";\n");
        s.append("export const SHARED = ").append(json.writeValueAsString(shared)).append(";\n");
        s.append("export const OTHER_ROOMS = ").append(json.writeValueAsString(orEmpty(p.otherRooms()))).append(";\n");
        s.append("const BEDROOM_WALL = ").append(p.bedroomWall()).append(", BEDROOM_END = ").append(p.bedroomEnd())
                .append(", BATHROOM_WALL = ").append(p.bathroomWall()).append(";\n");
        s.append("const SEEN = ").append(seen == null ? "null" : json.writeValueAsString(seen)).append(";\n");
        s.append("""
                // The name of the area or room a spot on the floor is in, or null beyond the walls.
                export function areaAt(x, z) {
                  if (x < INNER.x0 - 0.5 || x > INNER.x1 + 0.5 || z < INNER.z0 - 0.5 || z > INNER.z1 + 0.5) { return null; }
                  // Where a bed is read through the bedroom wall, the bedroom starts short of the wall.
                  if (z < BEDROOM_END) { return x > (SEEN && z < SEEN.upTo ? SEEN.at : BEDROOM_WALL) ? name('BEDROOM') : name('LIVING_ROOM'); }
                  if (x > BATHROOM_WALL) {
                    // Beyond the bathroom wall: the other room the spot is in (its optional fifth item, x0, z0, x1, z1),
                    // else the one whose name stands nearest.
                    const r = OTHER_ROOMS.find((o) => o[4] && x >= o[4][0] && x <= o[4][2] && z >= o[4][1] && z < o[4][3]);
                    if (r) { return r[0]; }
                    let best = null, d = Infinity;
                    for (const o of OTHER_ROOMS) { const e = Math.hypot(o[1] - x, o[2] - z); if (e < d) { d = e; best = o[0]; } }
                    return best;
                  }
                  return name('KITCHEN');
                }
                function name(id) { const a = AREAS.find((r) => r.id === id); return a ? a.name : null; }
                """);
        return s.toString();
    }

    private static <T> List<T> orEmpty(List<T> l) {
        return l == null ? List.of() : l;
    }
}
