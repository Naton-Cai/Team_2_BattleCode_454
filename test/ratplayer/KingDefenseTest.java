package ratplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import battlecode.common.Direction;
import battlecode.common.MapLocation;
import battlecode.common.Message;
import battlecode.common.RobotInfo;
import battlecode.common.Team;
import battlecode.common.UnitType;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import support.TestRobotController;

/** Decision checks through the king and baby turn handlers. */
public class KingDefenseTest {
  private static final MapLocation HERE = new MapLocation(8, 8);
  private static final MapLocation EAST = new MapLocation(9, 8);
  private static final MapLocation NORTH = new MapLocation(8, 9);
  private static final MapLocation WEST = new MapLocation(7, 8);

  @Before
  public void reset() {
    Config.reset();
    KingFormation.reset();
    RatKing.kingRegistry = new KingRegistry();
    RatKing.locationPublished = false;
    RatKing.resetHome();
    Trap.startofBackStabbing = 0;
    RobotPlayer.rng.setSeed(6147);
  }

  @After
  public void restore() {
    reset();
  }

  @Test
  public void kingRanksByFootprintDistanceThenHealthThenIdRegardlessOfSenseOrder()
      throws Exception {
    // Diagonal contact ties side contact. A farther opponent with 1 HP still ranks behind both.
    TestRobotController rc = king();
    RobotInfo farther = rat(4, Team.B, 1, new MapLocation(11, 11));
    RobotInfo side = rat(7, Team.B, 20, new MapLocation(10, 8));
    RobotInfo corner = rat(6, Team.B, 20, new MapLocation(10, 10));
    RobotInfo healthier = rat(5, Team.B, 21, new MapLocation(8, 10));
    rc.setNearbyRobotsOnTeam(new RobotInfo[] {farther, side, corner, healthier});
    // A refused engine squeak is attempted at most once.
    rc.setSqueakAccepted(false);
    RatKing.run(rc);
    rc.setNearbyRobotsOnTeam(new RobotInfo[] {healthier, corner, side, farther});
    RatKing.run(rc);
    String selected = "squeak:" + (KingDefense.DEFEND | KingFormation.pack(corner.getLocation()));
    assertEquals(List.of(selected, selected), calls(rc, "squeak:"));
  }

  @Test
  public void kingCallsAtTwoButSkipsThreeForSideAndCorner() throws Exception {
    TestRobotController rc = king();
    for (int dy : new int[] {0, 3}) {
      MapLocation within = new MapLocation(11, 8 + dy);
      rc.setNearbyRobotsOnTeam(new RobotInfo[] {rat(2, Team.B, 100, within)});
      RatKing.run(rc);
    }
    for (int dy : new int[] {0, 4}) {
      rc.setNearbyRobotsOnTeam(new RobotInfo[] {rat(2, Team.B, 100, new MapLocation(12, 8 + dy))});
      RatKing.run(rc);
    }
    assertEquals(
        List.of(
            "squeak:" + (KingDefense.DEFEND | KingFormation.pack(new MapLocation(11, 8))),
            "squeak:" + (KingDefense.DEFEND | KingFormation.pack(new MapLocation(11, 11)))),
        calls(rc, "squeak:"));
  }

  @Test
  public void kingMeasuresCatDistanceFromItsAsymmetricFootprint() throws Exception {
    TestRobotController rc = king();
    rc.setBackstabbingTeam(null);
    // A west cat reaches x=5 and qualifies. An east cat beginning at x=12 is too far.
    rc.setNearbyRobotsOnTeam(
        new RobotInfo[] {cat(new MapLocation(4, 8)), cat(new MapLocation(12, 8))});
    RatKing.run(rc);
    assertEquals(
        List.of("squeak:" + (KingDefense.DEFEND_CAT | KingFormation.pack(new MapLocation(5, 8)))),
        calls(rc, "squeak:"));
  }

  @Test
  public void lowHealthCatResponseTakesPriorityOverAReportedCat() throws Exception {
    Config.BABY_CAT_RESPONSE_STRATEGY = Config.CatResponseStrategy.BLOCK_AND_FLEE_WHEN_LOW_HEALTH;
    Message report = new Message(KingDefense.DEFEND_CAT | KingFormation.pack(EAST), 2, 20, WEST);
    TestRobotController rc = baby(report);
    RobotInfo cat = cat(EAST);
    rc.setNearbyRobots(new RobotInfo[] {cat});
    rc.setRobotAtLocation(cat);
    rc.setHealth(Config.BABY_CAT_FLEE_HEALTH);
    // A direct intercept must leave both the bite and movement for the normal cat policy.
    assertFalse(KingDefense.intercept(rc, report));
    assertTrue(calls(rc, "attack:").isEmpty());
    assertEquals(0, rc.moveCount());
  }

  @Test
  public void babyRanksCurrentCallsBeforePreviousThenByDistanceAndSender() throws Exception {
    // Two callers at equal distance tie on round; the lower ID is the defender's target.
    TestRobotController rc =
        baby(
            call(6, 20, new MapLocation(8, 11), NORTH),
            call(9, 20, EAST, NORTH),
            call(8, 20, WEST, EAST),
            call(1, 19, HERE, WEST),
            call(1, 18, HERE, WEST));
    rc.setRobotAtLocation(rat(23, Team.B, 100, EAST));
    BabyRat.run(rc);
    assertEquals(List.of("attack:" + EAST + ":0"), calls(rc, "attack:"));
  }

  @Test
  public void babyIgnoresOldCallAndDiscardsVisibleEmptyOrFriendlyTile() throws Exception {
    TestRobotController expired = baby(call(2, 18, WEST, EAST));
    expired.setRobotAtLocation(rat(23, Team.B, 100, EAST));
    BabyRat.run(expired);
    assertTrue(calls(expired, "attack:").isEmpty());

    RobotInfo cat =
        new RobotInfo(24, Team.NEUTRAL, UnitType.CAT, 4000, EAST, Direction.NORTH, 0, 0, null);
    for (RobotInfo replacement : new RobotInfo[] {null, rat(23, Team.A, 100, EAST), cat}) {
      TestRobotController rc = baby(call(2, 19, WEST, EAST));
      rc.setRobotAtLocation(replacement);
      rc.setMovementReady(true);
      rc.setCanMove(true);
      BabyRat.run(rc);
      assertEquals(0, rc.moveCount());
      assertTrue(calls(rc, "attack:").isEmpty());
    }
  }

  @Test
  public void onlyIndependentBabiesAtOrBelowTheCarrierThresholdRespond() throws Exception {
    Message defense = call(2, 20, WEST, EAST);
    TestRobotController rc = baby(defense);
    rc.setRobotAtLocation(rat(23, Team.B, 100, EAST));

    // Delivery is unavailable. An undelivered load above the limit keeps the worker on its job.
    rc.setRawCheese(Config.RAW_CHEESE_MINIMUM + 1);
    BabyRat.run(rc);
    rc.setRawCheese(Config.RAW_CHEESE_MINIMUM);
    rc.setBeingCarried(true);
    BabyRat.run(rc);
    rc.setBeingCarried(false);
    rc.setBeingThrown(true);
    BabyRat.run(rc);
    assertTrue(calls(rc, "attack:").isEmpty());

    rc.setBeingThrown(false);
    BabyRat.run(rc);
    assertEquals(List.of("attack:" + EAST + ":0"), calls(rc, "attack:"));
  }

  @Test
  public void configuredActionAndFormationPrioritySuppressDefense() throws Exception {
    Message defense = call(2, 20, WEST, EAST);
    TestRobotController rc = baby(defense);
    rc.setRobotAtLocation(rat(23, Team.B, 100, EAST));

    Config.BABY_ACTION_ORDER = new Config.BabyAction[0];
    BabyRat.run(rc);
    Config.BABY_ACTION_ORDER =
        new Config.BabyAction[] {Config.BabyAction.DIG_DIRT, Config.BabyAction.ATTACK};
    rc.setCanRemoveDirt(true);
    BabyRat.run(rc);
    assertEquals(1, calls(rc, "removeDirt:").size());

    Config.reset();
    KingFormation.reset();
    rc.setSqueaks(
        new Message[] {
          defense, new Message(KingFormation.RECRUIT | KingFormation.pack(NORTH), 3, 20, HERE)
        });
    BabyRat.run(rc);
    assertEquals(BabyRole.FODDER, BabyRat.role);
    assertTrue(calls(rc, "attack:").isEmpty());
  }

  @Test
  public void blockedDefenseStillAllowsAnOrdinaryAction() throws Exception {
    MapLocation target = new MapLocation(10, 8);
    TestRobotController rc = baby(call(2, 20, WEST, target));
    rc.setRobotAtLocation(rat(23, Team.B, 100, target));
    rc.setCanAttackWithCheese(false);
    rc.setMovementReady(true);
    rc.setCanRemoveDirt(true);
    // The defense cannot bite or step. Digging is still available at its configured position.
    BabyRat.run(rc);
    assertEquals(0, rc.moveCount());
    assertTrue(calls(rc, "attack:").isEmpty());
    assertEquals(1, calls(rc, "removeDirt:").size());
  }

  private static TestRobotController king() {
    TestRobotController rc = new TestRobotController();
    rc.setUnitType(UnitType.RAT_KING);
    rc.setLocation(HERE);
    rc.setRoundNum(20);
    rc.setBackstabbingTeam(Team.B);
    return rc;
  }

  private static TestRobotController baby(Message... messages) {
    TestRobotController rc = new TestRobotController();
    rc.setLocation(HERE);
    rc.setRoundNum(20);
    rc.setBackstabbingTeam(Team.B);
    rc.setGlobalCheese(1000);
    rc.setCanSenseLocation(true);
    rc.setCanAttackWithCheese(true);
    rc.setSqueaks(messages);
    return rc;
  }

  private static Message call(int id, int round, MapLocation source, MapLocation target) {
    return new Message(KingDefense.DEFEND | KingFormation.pack(target), id, round, source);
  }

  private static RobotInfo rat(int id, Team team, int hp, MapLocation loc) {
    return new RobotInfo(id, team, UnitType.BABY_RAT, hp, loc, Direction.NORTH, 0, 0, null);
  }

  private static RobotInfo cat(MapLocation loc) {
    return new RobotInfo(24, Team.NEUTRAL, UnitType.CAT, 4000, loc, Direction.NORTH, 0, 0, null);
  }

  private static List<String> calls(TestRobotController rc, String prefix) {
    return rc.calls().stream().filter(call -> call.startsWith(prefix)).toList();
  }
}
