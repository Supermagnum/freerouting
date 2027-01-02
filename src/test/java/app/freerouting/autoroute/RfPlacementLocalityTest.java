package app.freerouting.autoroute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.PlacementTestBoard.Pad;
import app.freerouting.autoroute.RfPlacementModel.NetLink;
import app.freerouting.autoroute.RfPlacementModel.Part;
import app.freerouting.core.RoutingJob;
import org.junit.jupiter.api.Test;

class RfPlacementLocalityTest {

  /** Twelve pads, three on each side of a 6 mm square. */
  private static Pad[] quad(String prefix, String... named) {
    Pad[] pads = new Pad[12];
    for (int i = 0; i < 12; i++) {
      double along = (i % 3 - 1) * 1.5;
      int side = i / 3;
      double x = side == 0 ? -3 : side == 2 ? 3 : along;
      double y = side == 1 ? -3 : side == 3 ? 3 : along;
      String net = i < named.length ? named[i] : prefix + i;
      pads[i] = new Pad(String.valueOf(i + 1), x, y, net);
    }
    return pads;
  }

  private static Part part(RfPlacementModel model, String name) {
    return model.partOf(model.job.board.components.get(name));
  }

  private static NetLink net(RfPlacementModel model, String name) {
    return model.nets.stream().filter(n -> n.name.equals(name)).findFirst().orElseThrow();
  }

  private static PlacementTestBoard seriesBoard() {
    PlacementTestBoard board = new PlacementTestBoard(80, 40);
    board.part("U1", 10, 20, true, quad("A", "LOCAL", "BUS"));
    board.part("U2", 70, 20, true, quad("B", "FAR", "BUS"));
    board.two("R1", 40, 20, false, "LOCAL", "FAR");
    return board;
  }

  @Test
  void localConnectionsWeighMoreThanThoseBetweenActiveParts() {
    RfPlacementModel model = PlacementTestBoard.givenModel(seriesBoard().dsnJob(null));
    RfCircuitPlacement.addTerms(model);
    assertTrue(net(model, "LOCAL").local);
    assertEquals(RfPlacementLocality.LOCAL_WEIGHT, net(model, "LOCAL").weight);
    assertFalse(net(model, "BUS").local);
    assertEquals(1.0, net(model, "BUS").weight);
    assertTrue(RfPlacementLocality.satellites(part(model, "U1")).contains(part(model, "R1")));
    assertTrue(model.room.isClose(part(model, "U1"), part(model, "R1")));
  }

  @Test
  void connectionBetweenPagesIsNotLocal() {
    RfPlacementModel model = PlacementTestBoard.givenModel(seriesBoard().dsnJob(null));
    part(model, "U1").page = "one";
    part(model, "R1").page = "one";
    part(model, "U2").page = "two";
    RfCircuitPlacement.addTerms(model);
    assertTrue(net(model, "LOCAL").local);
    assertFalse(net(model, "FAR").local);
  }

  @Test
  void searchBringsSeriesPartToTheLocalEnd() {
    RoutingJob job = seriesBoard().dsnJob(null);
    RfPlacementModel model = PlacementTestBoard.givenModel(job);
    part(model, "U1").page = "one";
    part(model, "R1").page = "one";
    part(model, "U2").page = "two";
    RfCircuitPlacement.addTerms(model);
    model.room.finish();
    new RfPlacementSearch(model, RfPlacementNetworks.load(job)).improveOnly(4000);
    assertTrue(part(model, "R1").centreX() < 25, "R1 at " + part(model, "R1").centreX());
  }

  private static RfPlacementModel escapeModel(double x) {
    PlacementTestBoard board = new PlacementTestBoard(60, 40);
    board.part("U1", x, 20, false, quad("N"));
    for (int i = 0; i < 12; i++) {
      board.two("R" + i, 50, 3 + 3 * i, false, "N" + i, "GND");
    }
    RoutingJob job = board.dsnJob(null);
    job.routerSettings.rf.layoutSpacing = 1.0;
    RfPlacementModel model = PlacementTestBoard.givenModel(job);
    model.room.finish();
    model.totalCost();
    return model;
  }

  @Test
  void escapeCostIsOffWithoutRoutingRoom() {
    RfPlacementModel model = PlacementTestBoard.givenModel(seriesBoard().dsnJob(null));
    model.room.finish();
    assertNull(model.room.escape);
  }

  @Test
  void boardEdgeAndOtherPartsTakeEscapeRoom() {
    RfPlacementModel model = escapeModel(20);
    RfPlacementEscape escape = model.room.escape;
    assertNotNull(escape);
    assertEquals(4, escape.sides.size());
    assertEquals(0.0, escape.missing(), 1.0e-9);
    Part chip = part(model, "U1");
    model.setCentre(chip, 3.6, -20, 0);
    assertTrue(escape.missing() > 1.0);
    model.setCentre(chip, 20, -20, 0);
    assertEquals(0.0, escape.missing(), 1.0e-9);
    // These resistors serve other sides, so they take room from the right side in full.
    for (int i = 0; i < 6; i++) {
      model.setCentre(part(model, "R" + i), 24.0, -17.5 - i, 0);
    }
    assertTrue(escape.missing() > 0.0);
    model.totalCost();
    final double refreshed = escape.missing();
    for (int i = 0; i < 6; i++) {
      model.setCentre(part(model, "R" + i), 40, -17.5 - i, 0);
    }
    assertEquals(0.0, escape.missing(), 1.0e-9);
    for (int i = 0; i < 6; i++) {
      model.setCentre(part(model, "R" + i), 24.0, -17.5 - i, 0);
    }
    assertEquals(refreshed, escape.missing(), 1.0e-9);
  }

  @Test
  void stackingUnderAnActivePartAndCrowdingTwoOfThemCost() {
    PlacementTestBoard board = new PlacementTestBoard(60, 40);
    board.part("U1", 15, 20, false, quad("N"));
    board.part("U2", 40, 20, false, quad("M"));
    for (int i = 0; i < 12; i++) {
      board.two("R" + i, 5 + 4 * i, 3, false, "N" + i, "GND");
      board.two("R" + (20 + i), 5 + 4 * i, 37, false, "M" + i, "GND");
    }
    RoutingJob job = board.dsnJob(null);
    job.routerSettings.rf.layoutSpacing = 1.0;
    RfPlacementModel model = PlacementTestBoard.givenModel(job);
    Part under = part(model, "R20");
    under.front = false;
    model.room.finish();
    RfPlacementEscape escape = model.room.escape;
    Part a = part(model, "U1");
    final Part b = part(model, "U2");
    assertEquals(0.0, escape.stackCost(a), 1.0e-9);
    assertEquals(0.0, escape.stackCost(under), 1.0e-9);
    model.setCentre(under, 15, -20, 0);
    assertTrue(escape.stackCost(under) > 0.0);
    model.setCentre(b, 23, -20, 0);
    assertTrue(escape.stackCost(a) > 0.0);
    assertEquals(0.0, escape.stackCost(b), 1.0e-9);
  }

  @Test
  void escapeSidesTurnWithThePart() {
    RfPlacementModel model = escapeModel(20);
    Part chip = part(model, "U1");
    for (int rot = 0; rot < model.rotations.length; rot++) {
      model.setCentre(chip, 20, -20, rot);
      model.totalCost();
      for (RfPlacementEscape.Side side : model.room.escape.sides) {
        RfPlacementModel.Pad pad = side.pads.get(1);
        double dx = chip.padAtX(pad) - chip.centreX();
        double dy = chip.padAtY(pad) - chip.centreY();
        double zx = (side.zone[0] + side.zone[2]) / 2 - chip.centreX();
        double zy = (side.zone[1] + side.zone[3]) / 2 - chip.centreY();
        assertTrue(dx * zx + dy * zy > 0.0, "rotation " + rot);
      }
    }
  }

  @Test
  void missingConnectionRaisesEscapeDemandOnlyWhileSteering() {
    RfPlacementModel model = escapeModel(3.6);
    RfPlacementEscape escape = model.room.escape;
    double before = escape.missing();
    Part chip = part(model, "U1");
    RfPlacementModel.Pad pad = escape.sides.get(0).pads.get(0);
    model.room.learn(chip.padAtX(pad), chip.padAtY(pad), 50, -20);
    model.totalCost();
    assertEquals(before, escape.missing(), 1.0e-9);
    model.room.steer(true);
    model.totalCost();
    assertTrue(escape.missing() > before);
  }
}
