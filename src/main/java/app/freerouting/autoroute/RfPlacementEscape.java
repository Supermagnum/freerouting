package app.freerouting.autoroute;

import app.freerouting.autoroute.RfPlacementModel.NetLink;
import app.freerouting.autoroute.RfPlacementModel.Pad;
import app.freerouting.autoroute.RfPlacementModel.Part;
import app.freerouting.autoroute.RfPlacementModel.Term;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Room that traces need to leave parts with many pins. In front of every side of such a part lies
 * an escape area sized for the traces and vias of the connections that leave there. The board edge,
 * holes, keepouts and the copper of other parts take room away, on the same layer and, for vias, on
 * the opposite side. Each connection that finds no room adds to the cost, so a narrow gap between
 * two such parts, or between one and the board edge, stays open. A fine grid also charges parts
 * that sit where many traces are expected to pass.
 */
final class RfPlacementEscape {

  // Parts with at least this many connected nets keep escape areas.
  static final int MIN_NETS = 8;
  // Area one escaping connection takes, in square via pitches: the via and the trace to it.
  private static final double AREA_PER_NET = 4.0;
  // Share of its area that a small part connected to the same side is charged for.
  private static final double SERVED_SHARE = 0.4;
  // Cost in millimetres of connection per connection that finds no room.
  private static final double WEIGHT = 8.0;
  // A part on the opposite side blocks vias only, so it counts less.
  private static final double OPPOSITE = 0.7;
  // Cost per square millimetre of copper stacked on the opposite side under such a part, where
  // it takes the places for vias. Parts that serve the part pay a share of it.
  private static final double STACK_WEIGHT = 8.0;
  private static final double STACK_SERVED = 0.5;
  // Gap kept between two such parts, in via pitches, and its cost per millimetre missing.
  private static final double APART = 4.0;
  private static final double APART_WEIGHT = 10.0;
  // Connections to a part this close on the same side leave without a via.
  private static final double LOCAL_MM = 3.0;
  private static final double LOCAL_SHARE = 0.3;
  // Deepest escape area. Beyond it traces have spread out.
  private static final double MAX_DEPTH_MM = 6.0;
  // Cell of the grid that marks what lies outside the board.
  private static final double CELL_MM = 2.0;
  // Extra demand learned from one missing connection, and its limit.
  private static final double LEARNED = 0.2;
  private static final double LEARNED_MAX = 1.0;

  /** One side of a part with many pins. */
  static final class Side {
    Part owner;
    int side;
    final List<Pad> pads = new ArrayList<>();
    final List<Double> widths = new ArrayList<>();
    boolean[] served;
    double need;
    double learned;
    double depth;
    final double[] zone = new double[4];
    double area;
    double fixed;
    double taken;
  }

  /** Width of the channel one net needs, in trace pitches of the default class. */
  interface Widths {
    double of(NetLink link);
  }

  private final RfPlacementModel model;
  private final Widths widths;
  private final double channel;
  private final double perNet;
  private final double apart;
  private final List<Part> owners = new ArrayList<>();
  private final boolean[][] serves;
  private final double scale;
  final List<Side> sides = new ArrayList<>();
  private final Part[] parts;
  private final boolean[] owner;
  private final List<List<Side>> sidesOf = new ArrayList<>();
  // Copper box of each part as last counted, and whether it was counted.
  private final double[][] seen;
  private final boolean[] counted;
  private final int[] seenRot;
  private final double[][][] unions;
  private final double cell;
  private final int columns;
  private final int rows;
  private final boolean[] off;
  private boolean steering;

  RfPlacementEscape(
      RfPlacementModel model, Widths widths, double channel, double viaPitch, double scale) {
    this.model = model;
    this.widths = widths;
    this.channel = channel;
    this.perNet = AREA_PER_NET * viaPitch * viaPitch;
    this.apart = APART * viaPitch;
    this.scale = scale;
    double[] b = model.bounds;
    cell = Math.max(CELL_MM, Math.max(b[2] - b[0], b[3] - b[1]) / 150.0);
    columns = (int) Math.ceil((b[2] - b[0]) / cell) + 1;
    rows = (int) Math.ceil((b[3] - b[1]) / cell) + 1;
    off = new boolean[columns * rows];
    for (int r = 0; r < rows; r++) {
      for (int c = 0; c < columns; c++) {
        off[r * columns + c] = !model.contains(b[0] + (c + 0.5) * cell, b[1] + (r + 0.5) * cell);
      }
    }
    parts = model.parts.toArray(new Part[0]);
    owner = new boolean[parts.length];
    serves = new boolean[parts.length][];
    seen = new double[parts.length][4];
    counted = new boolean[parts.length];
    seenRot = new int[parts.length];
    unions = new double[parts.length][][];
    for (Part part : parts) {
      List<Side> own = new ArrayList<>();
      sidesOf.add(own);
      int n = part.copper.boxes.length;
      unions[part.index] = new double[n][];
      for (int r = 0; r < n; r++) {
        unions[part.index][r] = copperUnion(part, r);
      }
      if (!part.can && (part.movable || part.placed) && !part.pads.isEmpty()) {
        findSides(part, own);
      }
      owner[part.index] = !own.isEmpty();
      sides.addAll(own);
      if (!own.isEmpty()) {
        owners.add(part);
        serves[part.index] = new boolean[parts.length];
        for (Side side : own) {
          for (int i = 0; i < parts.length; i++) {
            serves[part.index][i] |= side.served[i];
          }
        }
      }
    }
  }

  private static double[] copperUnion(Part part, int rot) {
    double[] u = RfPlacementModel.emptyBox();
    for (int i = 0; i < part.copper.pads; i++) {
      double[] b = part.copper.boxes[rot][i];
      RfPlacementModel.extend(u, b[0], b[1]);
      RfPlacementModel.extend(u, b[2], b[3]);
    }
    return u;
  }

  private static NetLink linkOf(Pad pad) {
    return pad.net != null ? pad.net : pad.planeRail;
  }

  private void findSides(Part part, List<Side> own) {
    Set<NetLink> nets = new HashSet<>();
    for (Pad pad : part.pads) {
      if (linkOf(pad) != null) {
        nets.add(linkOf(pad));
      }
    }
    if (nets.size() < MIN_NETS) {
      return;
    }
    double[] u = unions[part.index][0];
    Side[] four = new Side[4];
    Set<NetLink> used = new HashSet<>();
    for (Pad pad : part.pads) {
      NetLink link = linkOf(pad);
      if (link == null || !used.add(link)) {
        continue;
      }
      double x = part.padX[0][pad.index];
      double y = part.padY[0][pad.index];
      double[] d = {x - u[0], y - u[1], u[2] - x, u[3] - y};
      int best = 0;
      for (int i = 1; i < 4; i++) {
        if (d[i] < d[best] - 1.0e-9) {
          best = i;
        }
      }
      if (four[best] == null) {
        four[best] = new Side();
        four[best].owner = part;
        four[best].side = best;
        four[best].served = new boolean[parts.length];
      }
      Side side = four[best];
      side.pads.add(pad);
      side.widths.add(widths.of(link));
      for (Part other : link.parts) {
        if (other != part && (link.parts.size() <= 6 || model.room.isClose(part, other))) {
          side.served[other.index] = true;
        }
      }
    }
    for (Side side : four) {
      if (side != null) {
        for (double w : side.widths) {
          side.need += w;
        }
        side.depth = depthOf(side);
        own.add(side);
      }
    }
  }

  private double demand(Side side) {
    return side.need * (steering ? 1.0 + side.learned : 1.0);
  }

  private double depthOf(Side side) {
    double[] u = unions[side.owner.index][0];
    double length = (side.side & 1) == 0 ? u[3] - u[1] : u[2] - u[0];
    return Math.max(
        2.0 * channel, Math.min(MAX_DEPTH_MM, demand(side) * perNet / Math.max(1.0, length)));
  }

  /** Side in the current rotation: 0 left, 1 bottom, 2 right, 3 top. */
  private int turned(Side side) {
    Part part = side.owner;
    if (!part.movable || part.rot == 0) {
      return side.side;
    }
    double turn = part.mirror * (model.rotations[part.rot] - model.rotations[0]);
    return Math.floorMod(side.side + (int) Math.round(turn / 90.0), 4);
  }

  private void place(Side side) {
    Part part = side.owner;
    double[] u = unions[part.index][part.rot];
    double x0 = part.posX + u[0];
    double y0 = part.posY + u[1];
    double x1 = part.posX + u[2];
    double y1 = part.posY + u[3];
    double d = side.depth;
    // Traces spread sideways a little as they leave.
    double flare = d * 0.5;
    double[] z = side.zone;
    switch (turned(side)) {
      case 0 -> set(z, x0 - d, y0 - flare, x0, y1 + flare);
      case 1 -> set(z, x0 - flare, y0 - d, x1 + flare, y0);
      case 2 -> set(z, x1, y0 - flare, x1 + d, y1 + flare);
      default -> set(z, x0 - flare, y1, x1 + flare, y1 + d);
    }
    side.area = (z[2] - z[0]) * (z[3] - z[1]);
    side.fixed = outside(z, side.area);
    for (double[] obstacle : model.obstacles) {
      side.fixed += overlap(z, obstacle);
    }
    side.taken = 0.0;
    for (Part other : parts) {
      if (counted[other.index]) {
        side.taken += share(side, other);
      }
    }
  }

  private static void set(double[] z, double a, double b, double c, double d) {
    z[0] = a;
    z[1] = b;
    z[2] = c;
    z[3] = d;
  }

  private static double overlap(double[] a, double[] b) {
    double w = Math.min(a[2], b[2]) - Math.max(a[0], b[0]);
    if (w <= 0.0) {
      return 0.0;
    }
    double h = Math.min(a[3], b[3]) - Math.max(a[1], b[1]);
    return h > 0.0 ? w * h : 0.0;
  }

  private double share(Side side, Part other) {
    Part from = side.owner;
    if (other == from) {
      return 0.0;
    }
    double area = overlap(side.zone, seen[other.index]);
    if (area == 0.0) {
      return 0.0;
    }
    if (other.front != from.front && !other.through && !from.through) {
      area *= OPPOSITE;
    }
    if (side.served[other.index] && !owner[other.index]) {
      area *= SERVED_SHARE;
    }
    return area;
  }

  /** Area of the zone that lies outside the board. */
  private double outside(double[] z, double area) {
    double lost = area - overlap(z, model.bounds);
    int c0 = column(z[0]);
    int c1 = column(z[2]);
    int r0 = row(z[1]);
    int r1 = row(z[3]);
    int out = 0;
    for (int r = r0; r <= r1; r++) {
      for (int c = c0; c <= c1; c++) {
        if (off[r * columns + c]) {
          out++;
        }
      }
    }
    return out == 0 ? lost : Math.max(lost, area * out / ((c1 - c0 + 1) * (r1 - r0 + 1)));
  }

  private int column(double x) {
    return Math.max(0, Math.min(columns - 1, (int) Math.floor((x - model.bounds[0]) / cell)));
  }

  private int row(double y) {
    return Math.max(0, Math.min(rows - 1, (int) Math.floor((y - model.bounds[1]) / cell)));
  }

  private static boolean counts(Part part) {
    return part.placed && !part.can && part.copper.pads > 0;
  }

  private void remember(Part part) {
    int i = part.index;
    counted[i] = counts(part);
    seenRot[i] = part.rot;
    if (counted[i]) {
      double[] u = unions[i][part.rot];
      set(seen[i], part.posX + u[0], part.posY + u[1], part.posX + u[2], part.posY + u[3]);
    }
  }

  /** Brings the counted areas up to date with the parts that moved. */
  private void sync() {
    List<Part> moved = null;
    for (Part part : parts) {
      int i = part.index;
      boolean now = counts(part);
      if (now == counted[i]) {
        if (!now) {
          continue;
        }
        double[] u = unions[i][part.rot];
        if (seenRot[i] == part.rot
            && seen[i][0] == part.posX + u[0]
            && seen[i][1] == part.posY + u[1]) {
          continue;
        }
      }
      if (counted[i]) {
        for (Side side : sides) {
          side.taken -= share(side, part);
        }
      }
      remember(part);
      if (counted[i]) {
        for (Side side : sides) {
          side.taken += share(side, part);
        }
      }
      if (owner[i]) {
        if (moved == null) {
          moved = new ArrayList<>();
        }
        moved.add(part);
      }
    }
    if (moved != null) {
      for (Part part : moved) {
        for (Side side : sidesOf.get(part.index)) {
          place(side);
        }
      }
    }
  }

  private double missingNow(Side side) {
    if (!counted[side.owner.index] || side.owner.host != null) {
      return 0.0;
    }
    double need = demand(side);
    double wanted = Math.min(side.area, need * perNet);
    double free = Math.max(0.0, side.area - side.fixed - side.taken);
    return wanted <= 0.0 ? 0.0 : Math.max(0.0, wanted - free) / wanted * need;
  }

  /** Connections of this side that find no room. */
  double missing(Side side) {
    sync();
    return missingNow(side);
  }

  /** Connections of all sides that find no room. */
  double missing() {
    sync();
    double total = 0.0;
    for (Side side : sides) {
      total += missingNow(side);
    }
    return total;
  }

  void addTerms() {
    for (Part part : parts) {
      remember(part);
    }
    for (Side side : sides) {
      place(side);
    }
    if (!sides.isEmpty()) {
      Term term =
          new Term() {
            @Override
            double compute() {
              return WEIGHT * scale * missing();
            }
          };
      for (Part part : parts) {
        if (part.movable && !part.can && part.copper.pads > 0) {
          term.parts.add(part);
        }
      }
      model.addTerm(term);
    }
    for (Part part : parts) {
      if (part.can || part.copper.pads == 0 || owners.isEmpty()) {
        continue;
      }
      Term term =
          new Term() {
            @Override
            double compute() {
              return part.placed && part.host == null ? scale * stackCost(part) : 0.0;
            }
          };
      if (part.movable) {
        term.parts.add(part);
      }
      for (Part other : owners) {
        if (other != part && other.movable && (owner[part.index] || opposite(part, other))) {
          term.parts.add(other);
        }
      }
      if (!term.parts.isEmpty()) {
        model.addTerm(term);
      }
    }
  }

  private static boolean opposite(Part a, Part b) {
    return a.front != b.front && !a.through && !b.through;
  }

  /** Cost of stacking this part under parts with many pins, and of crowding such parts. */
  double stackCost(Part part) {
    double[] u = unions[part.index][part.rot];
    double x0 = part.posX + u[0];
    double y0 = part.posY + u[1];
    double x1 = part.posX + u[2];
    double y1 = part.posY + u[3];
    boolean own = owner[part.index];
    double cost = 0.0;
    for (Part other : owners) {
      if (other == part || !other.placed || other.host != null) {
        continue;
      }
      if (own && other.index < part.index) {
        continue;
      }
      double[] v = unions[other.index][other.rot];
      double gx = Math.max(other.posX + v[0] - x1, x0 - (other.posX + v[2]));
      double gy = Math.max(other.posY + v[1] - y1, y0 - (other.posY + v[3]));
      if (opposite(part, other)) {
        if (gx < 0.0 && gy < 0.0) {
          double w = Math.min(x1, other.posX + v[2]) - Math.max(x0, other.posX + v[0]);
          double h = Math.min(y1, other.posY + v[3]) - Math.max(y0, other.posY + v[1]);
          double share = !own && serves[other.index][part.index] ? STACK_SERVED : 1.0;
          cost += STACK_WEIGHT * share * w * h;
        }
      } else if (own && gx < apart && gy < apart) {
        double gap = Math.hypot(Math.max(0.0, gx), Math.max(0.0, gy));
        cost += APART_WEIGHT * Math.max(0.0, apart - gap);
      }
    }
    return cost;
  }

  /** Recomputes how many connections leave each side. */
  void refresh() {
    for (Part part : parts) {
      remember(part);
    }
    for (Side side : sides) {
      double need = 0.0;
      for (int i = 0; i < side.pads.size(); i++) {
        Pad pad = side.pads.get(i);
        double share = pad.planeRail != null ? 0.5 : leaves(side.owner, pad) ? 1.0 : LOCAL_SHARE;
        need += share * side.widths.get(i);
      }
      side.need = need;
      side.depth = depthOf(side);
      place(side);
    }
  }

  private static boolean leaves(Part owner, Pad pad) {
    double x = owner.padAtX(pad);
    double y = owner.padAtY(pad);
    double best = Double.POSITIVE_INFINITY;
    boolean same = false;
    for (Pad other : pad.net.pads) {
      if (other.part == owner || !other.part.placed) {
        continue;
      }
      double d = Math.hypot(other.part.padAtX(other) - x, other.part.padAtY(other) - y);
      if (d < best) {
        best = d;
        same = other.part.front == owner.front || other.part.through;
      }
    }
    return !(same && best < LOCAL_MM);
  }

  /** Raises the demand of the sides at the ends of a connection that could not be routed. */
  void learn(double x0, double y0, double x1, double y1) {
    for (Side side : sides) {
      for (Pad pad : side.pads) {
        double x = side.owner.padAtX(pad);
        double y = side.owner.padAtY(pad);
        if (Math.hypot(x - x0, y - y0) < 1.0 || Math.hypot(x - x1, y - y1) < 1.0) {
          side.learned = Math.min(LEARNED_MAX, side.learned + LEARNED);
          break;
        }
      }
    }
  }

  void steer(boolean on) {
    steering = on;
  }
}
