package app.freerouting.autoroute;

import app.freerouting.autoroute.RfPlacementModel.NetLink;
import app.freerouting.autoroute.RfPlacementModel.Part;
import java.util.ArrayList;
import java.util.List;

/**
 * Tells local connections from those that travel between circuits. A local connection joins a few
 * parts around at most one active part or connector, such as a series resistor at a pin, the
 * inductor of a regulator or the parts of a filter. People keep such parts at the pin they serve
 * and let the connection between circuits take the length. With equal weights the placer leaves a
 * series part halfway, which fills the board with avoidable traces.
 */
final class RfPlacementLocality {

  // A local connection joins at most this many parts.
  static final int MAX_PARTS = 6;
  // Weight of a local connection relative to one that travels between circuits.
  static final double LOCAL_WEIGHT = 4.0;

  private RfPlacementLocality() {}

  /** Whether other parts gather around this one: an active part, a connector or any large part. */
  static boolean anchor(Part part) {
    return part.pads.size() >= 5
        || ("connector".equals(part.kind) && !part.movable)
        || (part.isIc() && part.pads.size() >= 4);
  }

  /** Whether the net stays inside one circuit around at most one anchor. */
  static boolean local(NetLink link) {
    if (link.parts.size() > MAX_PARTS) {
      return false;
    }
    int anchors = 0;
    String page = link.parts.get(0).page;
    for (Part part : link.parts) {
      if (!part.page.equals(page)) {
        return false;
      }
      if (anchor(part)) {
        anchors++;
      }
    }
    return anchors <= 1;
  }

  static void apply(RfPlacementModel model) {
    for (NetLink link : model.nets) {
      if (!local(link)) {
        continue;
      }
      link.local = true;
      // A supply net this small is routed like any other and belongs to its regulator.
      link.weight = Math.max(link.weight, LOCAL_WEIGHT);
      for (Part a : link.parts) {
        if (anchor(a)) {
          for (Part b : link.parts) {
            if (a != b) {
              model.room.keepClose(a, b);
            }
          }
        }
      }
    }
  }

  /** The anchor that a small part serves over a local connection, or null. */
  static Part ownerOf(Part part) {
    if (anchor(part)) {
      return null;
    }
    for (NetLink link : part.nets) {
      if (link.local) {
        for (Part other : link.parts) {
          if (anchor(other)) {
            return other;
          }
        }
      }
    }
    return null;
  }

  /** Small parts that serve the anchor over local connections. */
  static List<Part> satellites(Part anchor) {
    List<Part> result = new ArrayList<>();
    if (!anchor(anchor)) {
      return result;
    }
    for (NetLink link : anchor.nets) {
      if (link.local) {
        for (Part other : link.parts) {
          if (other != anchor && !result.contains(other)) {
            result.add(other);
          }
        }
      }
    }
    return result;
  }

  /** Length of the local connections of a part. */
  static double stretch(RfPlacementModel model, Part part) {
    double total = 0.0;
    for (NetLink link : part.nets) {
      if (link.local) {
        total += model.netLength(link);
      }
    }
    return total;
  }
}
