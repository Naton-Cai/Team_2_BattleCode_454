package ratplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import battlecode.common.Direction;
import battlecode.common.GameActionException;
import battlecode.common.MapLocation;
import battlecode.common.Message;
import battlecode.common.RobotController;
import battlecode.common.RobotInfo;
import battlecode.common.Team;
import battlecode.common.UnitType;
import battlecode.crossplay.CrossPlayLanguage;
import battlecode.server.GameInfo;
import battlecode.server.GameMaker;
import battlecode.world.GameWorld;
import battlecode.world.InternalRobot;
import battlecode.world.LiveMap;
import battlecode.world.MapSymmetry;
import battlecode.world.control.NullControlProvider;
import battlecode.world.control.PlayerControlProvider;
import battlecode.world.control.TeamControlProvider;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.After;
import org.junit.Test;

/** Local defense through the instrumented production robot loop. */
public class KingDefenseEngineTest {
  private static final MapLocation KING = new MapLocation(8, 8);
  private static final MapLocation RAIDER = new MapLocation(10, 8);
  private static final MapLocation WORKER = new MapLocation(11, 10);
  private static final MapLocation DISTANT_CAT = new MapLocation(15, 3);

  private GameWorld world;
  private Team defenders;
  private PlayerControlProvider player;
  private ByteArrayOutputStream output;
  private int kingPeak;
  private int babyPeak;

  @After
  public void stop() {
    if (player != null) {
      player.matchEnded();
    }
  }

  @Test
  public void raidProtectsKingWithEitherTurnOrder() {
    for (Team side : new Team[] {Team.A, Team.B}) {
      String baseline = System.getenv("KING_DEFENSE_BASELINE_CLASSES");
      int baselineHealth = baseline == null ? 150 : raid(side, baseline, false);
      int candidateHealth = raid(side, classes(), true);
      assertTrue(
          "Candidate king survives with more HP on " + side, candidateHealth > baselineHealth);
    }
  }

  private int raid(Team side, String classes, boolean defenseExpected) {
    UnitType king = UnitType.RAT_KING;
    UnitType baby = UnitType.BABY_RAT;
    // LiveMap sorts initial robots by ID. Swap the IDs to change the engine's turn order.
    int kingId = side == Team.A ? 1 : 2;
    int workerId = side == Team.A ? 2 : 1;
    int[] bites = {0};
    // Stationary raider initiates betrayal in round 2 and bites whenever legally able.
    NullControlProvider attacker =
        new NullControlProvider() {
          @Override
          public void runRobot(InternalRobot robot) {
            RobotController rc = robot.getController();
            if (robot.getID() == 4
                && rc.getRoundNum() >= 2
                && rc.canAttack(KING.add(Direction.EAST), 0)) {
              try {
                rc.attack(KING.add(Direction.EAST), 0);
                bites[0]++;
              } catch (GameActionException e) {
                throw new AssertionError(e);
              }
            }
          }
        };
    start(
        side,
        classes,
        attacker,
        DISTANT_CAT,
        body(kingId, side, king, KING, Direction.NORTH),
        body(workerId, side, baby, WORKER, Direction.NORTH),
        body(3, side.opponent(), king, new MapLocation(17, 17), Direction.SOUTH),
        body(4, side.opponent(), baby, RAIDER, Direction.WEST));
    InternalRobot leader = robot(kingId);
    InternalRobot helper = robot(workerId);
    leader.addHealth(-240);
    robot(4).addHealth(-70);
    int holdUntilCall = side == Team.A ? 30 : 40;
    helper.setTurningCooldownTurns(holdUntilCall);
    helper.setMovementCooldownTurns(holdUntilCall);

    // Nearby opposition and unexplained ally damage must leave cooperation intact.
    round("quiet and ally HP loss");
    assertNull(leader.getController().getBackstabbingTeam());
    assertEquals(0, leader.getSentMessagesCount());
    assertEquals(30, robot(4).getHealth());
    round("first hostile contact");
    assertEquals(side.opponent(), leader.getController().getBackstabbingTeam());
    assertEquals(1, bites[0]);
    assertEquals(0, leader.getSentMessagesCount());
    assertFalse(helper.getController().canSenseLocation(RAIDER));

    int firstCall = 0;
    int firstBite = 0;
    for (int r = 3; r <= 22; r++) {
      round("raid");
      if (firstCall == 0 && leader.getSentMessagesCount() > 0) {
        firstCall = r;
        Message[] calls = helper.getController().readSqueaks(r);
        assertEquals(1, calls.length);
        assertEquals(KingDefense.DEFEND | KingFormation.pack(RAIDER), calls[0].getBytes());
      }
      if (firstBite == 0 && (robot(4) == null || robot(4).getHealth() < 30)) {
        firstBite = r;
      }
    }
    if (defenseExpected) {
      assertEquals(3, firstCall);
      assertEquals(side == Team.A ? 3 : 4, firstBite);
      assertNull("Worker removes the raider", robot(4));
    } else {
      assertEquals(0, firstCall);
      assertEquals(0, firstBite);
      assertEquals(21, bites[0]);
    }
    int health = leader.getHealth();
    System.out.printf(
        "Raid defender=%s defense=%s firstCall=%d firstDefenderBite=%d attackerBites=%d kingHP=%d cheeseDelivered=%d kingPeak=%d babyPeak=%d%n",
        side,
        defenseExpected,
        firstCall,
        firstBite,
        bites[0],
        health,
        world.getTeamInfo().getCheeseTransferred(side),
        kingPeak,
        babyPeak);
    stop();
    player = null;
    return health;
  }

  @Test
  public void opposingKingNearEdgeReportsLowestNearestTileWithCrowdedVision() {
    MapLocation edgeKing = new MapLocation(1, 1);
    RobotInfo ally = body(1, Team.A, UnitType.RAT_KING, edgeKing, Direction.NORTH);
    // The enemy's bottom edge is y=3, one step from our top edge. All three tiles tie.
    RobotInfo enemy = body(4, Team.B, UnitType.RAT_KING, new MapLocation(1, 4), Direction.SOUTH);
    RobotInfo otherKing =
        body(3, Team.A, UnitType.RAT_KING, new MapLocation(5, 1), Direction.NORTH);
    RobotInfo[] bodies = new RobotInfo[11];
    bodies[0] = ally;
    bodies[1] = otherKing;
    bodies[2] = enemy;
    bodies[3] = body(2, Team.A, UnitType.BABY_RAT, new MapLocation(3, 1), Direction.NORTH);
    for (int i = 4; i < bodies.length; i++) {
      bodies[i] =
          body(10 + i, Team.A, UnitType.BABY_RAT, new MapLocation(i - 4, 6), Direction.NORTH);
    }
    start(Team.A, classes(), new NullControlProvider(), DISTANT_CAT, bodies);
    world.backstab(Team.B);
    round("crowded multi-king edge");
    Message[] calls = robot(2).getController().readSqueaks(1);
    assertEquals(2, calls.length);
    assertEquals(1, calls[0].getSenderID());
    assertEquals(new MapLocation(0, 3), KingFormation.unpack(calls[0].getBytes()));
    assertEquals(KingDefense.DEFEND, KingFormation.tagOf(calls[0].getBytes()));
    assertEquals(3, calls[1].getSenderID());
    assertEquals(new MapLocation(2, 3), KingFormation.unpack(calls[1].getBytes()));
  }

  @Test
  public void cooperativeWorkerTurnsStepsAndBitesCatOnTheCallRound() {
    MapLocation helper = new MapLocation(10, 8);
    MapLocation cat = new MapLocation(10, 10);
    MapLocation opposingRat = new MapLocation(8, 10);
    start(
        Team.A,
        classes(),
        new NullControlProvider(),
        cat,
        body(1, Team.A, UnitType.RAT_KING, KING, Direction.NORTH),
        body(2, Team.A, UnitType.BABY_RAT, helper, Direction.EAST),
        body(3, Team.B, UnitType.RAT_KING, new MapLocation(17, 17), Direction.SOUTH),
        body(4, Team.B, UnitType.BABY_RAT, opposingRat, Direction.SOUTH));
    InternalRobot worker = robot(2);
    int catHealth = robot(5).getHealth();
    // The worker starts out of bite range and facing away from both threats.
    assertFalse(worker.getController().canSenseLocation(cat));
    round("cooperative cat interception");

    Message[] calls = worker.getController().readSqueaks(1);
    assertEquals(1, calls.length);
    assertEquals(KingDefense.DEFEND_CAT | KingFormation.pack(cat), calls[0].getBytes());
    assertEquals(helper.add(Direction.NORTH), worker.getLocation());
    assertTrue("The worker bites the cat after its step", robot(5).getHealth() < catHealth);
    assertEquals(100, robot(4).getHealth());
    assertNull(worker.getController().getBackstabbingTeam());
  }

  @Test
  public void adjacentCatHandlingWinsOverDefense() {
    MapLocation helper = new MapLocation(10, 9);
    MapLocation cat = new MapLocation(10, 10);
    start(
        Team.A,
        classes(),
        new NullControlProvider(),
        cat,
        body(1, Team.A, UnitType.RAT_KING, KING, Direction.NORTH),
        body(2, Team.A, UnitType.BABY_RAT, helper, Direction.NORTH),
        body(3, Team.B, UnitType.RAT_KING, new MapLocation(17, 17), Direction.SOUTH),
        body(4, Team.B, UnitType.BABY_RAT, RAIDER, Direction.WEST));
    int kingHP = robot(1).getHealth();
    robot(5).setMovementCooldownTurns(100);
    robot(5).setActionCooldownTurns(100);
    round("cooperative cat damage");
    assertTrue(robot(1).getHealth() < kingHP);
    assertNull(robot(1).getController().getBackstabbingTeam());
    assertEquals(1, robot(1).getSentMessagesCount());

    world.backstab(Team.B);
    robot(2).setActionCooldownTurns(0);
    int catHP = robot(5).getHealth();
    round("adjacent cat");
    Message[] calls = robot(2).getController().readSqueaks(2);
    assertEquals(1, calls.length);
    assertEquals(KingDefense.DEFEND, KingFormation.tagOf(calls[0].getBytes()));
    assertEquals(100, robot(4).getHealth());
    assertTrue("The visible cat gets bitten first", robot(5).getHealth() < catHP);
  }

  @Test
  public void catRevealedByDefenseTurnStillTakesPriorityOverRaider() {
    MapLocation cat = new MapLocation(10, 6);
    start(
        Team.A,
        classes(),
        new NullControlProvider(),
        cat,
        body(1, Team.A, UnitType.RAT_KING, KING, Direction.NORTH),
        body(2, Team.A, UnitType.BABY_RAT, new MapLocation(11, 9), Direction.EAST),
        body(3, Team.B, UnitType.RAT_KING, new MapLocation(17, 17), Direction.SOUTH),
        body(4, Team.B, UnitType.BABY_RAT, RAIDER, Direction.WEST));
    world.backstab(Team.B);
    assertEquals(0, Cats.detectCats(robot(2).getController()).length);
    round("cat revealed after turning toward raider");
    assertEquals(100, robot(4).getHealth());
  }

  @Test
  public void discardedCallDoesNotSteerWanderingOntoTheEmptyTile() {
    MapLocation helper = new MapLocation(11, 9);
    start(
        Team.A,
        classes(),
        new NullControlProvider(),
        DISTANT_CAT,
        body(1, Team.A, UnitType.RAT_KING, KING, Direction.NORTH),
        body(2, Team.A, UnitType.BABY_RAT, helper, Direction.EAST),
        body(3, Team.B, UnitType.RAT_KING, new MapLocation(17, 17), Direction.SOUTH),
        body(4, Team.B, UnitType.BABY_RAT, RAIDER, Direction.WEST));
    world.backstab(Team.B);
    InternalRobot worker = robot(2);
    // Hold the worker until the next round so a genuine squeak outlives its target.
    worker.setTurningCooldownTurns(20);
    worker.setMovementCooldownTurns(20);
    round("king issues the original call");
    assertEquals(1, worker.getController().readSqueaks(1).length);
    world.destroyRobot(4);
    assertFalse(worker.getController().canSenseLocation(RAIDER));

    round("worker turns and sees the empty target tile");
    assertEquals(Direction.SOUTHWEST, worker.getDirection());
    assertEquals(helper, worker.getLocation());
  }

  @Test
  public void kingUsesFinalFootprintAfterMoving() {
    MapLocation threat = new MapLocation(12, 8);
    start(
        Team.A,
        classes(),
        new NullControlProvider(),
        DISTANT_CAT,
        body(1, Team.A, UnitType.RAT_KING, KING, Direction.EAST),
        body(2, Team.A, UnitType.BABY_RAT, WORKER, Direction.NORTH),
        body(3, Team.B, UnitType.RAT_KING, new MapLocation(17, 17), Direction.SOUTH),
        body(4, Team.B, UnitType.BABY_RAT, threat, Direction.WEST));
    world.backstab(Team.B);
    // Only an east step fits the king's whole footprint. That step brings the gap from 3 to 2.
    for (Direction direction : new Direction[] {Direction.NORTH, Direction.SOUTH, Direction.WEST}) {
      world.setDirt(KING.translate(2 * direction.dx, 2 * direction.dy), true);
    }
    robot(1).setMovementCooldownTurns(0);
    round("final footprint");
    assertEquals(KING.add(Direction.EAST), robot(1).getLocation());
    assertEquals(1, robot(1).getSentMessagesCount());
    assertEquals(
        threat, KingFormation.unpack(robot(2).getController().readSqueaks(1)[0].getBytes()));
  }

  @Test
  public void loadedBabiesDeliverBeforeConsideringDefense() {
    MapLocation carrier = new MapLocation(10, 9);
    start(
        Team.A,
        classes(),
        new NullControlProvider(),
        DISTANT_CAT,
        body(1, Team.A, UnitType.RAT_KING, KING, Direction.NORTH),
        body(2, Team.A, UnitType.BABY_RAT, carrier, Direction.WEST),
        body(3, Team.B, UnitType.RAT_KING, new MapLocation(17, 17), Direction.SOUTH),
        body(4, Team.B, UnitType.BABY_RAT, RAIDER, Direction.WEST));
    world.backstab(Team.B);
    robot(2).addCheese(60);
    round("carrier delivers");
    assertEquals(60, world.getTeamInfo().getCheeseTransferred(Team.A));
    assertEquals(0, robot(2).getCheese());
    assertEquals(100, robot(4).getHealth());
  }

  @Test
  public void coolingActionStillAllowsDefenseMovementAndCoolingMovementStillAllowsBite() {
    start(
        Team.A,
        classes(),
        new NullControlProvider(),
        DISTANT_CAT,
        body(1, Team.A, UnitType.RAT_KING, KING, Direction.NORTH),
        body(2, Team.A, UnitType.BABY_RAT, WORKER, Direction.NORTH),
        body(3, Team.B, UnitType.RAT_KING, new MapLocation(17, 17), Direction.SOUTH),
        body(4, Team.B, UnitType.BABY_RAT, RAIDER, Direction.WEST));
    world.backstab(Team.B);
    InternalRobot helper = robot(2);
    helper.setActionCooldownTurns(20);
    round("movement while bite cools");
    assertNotEquals(WORKER, helper.getLocation());
    assertEquals(100, robot(4).getHealth());

    // The new position is in range. Hold movement and turning so only the bite can fire.
    MapLocation intercept = helper.getLocation();
    helper.setMovementCooldownTurns(100);
    helper.setTurningCooldownTurns(100);
    round("bite while movement and turning cool");
    assertEquals(intercept, helper.getLocation());
    assertEquals(90, robot(4).getHealth());
  }

  private void start(
      Team side, String classes, NullControlProvider enemy, MapLocation cat, RobotInfo... bodies) {
    defenders = side;
    kingPeak = 0;
    babyPeak = 0;
    output = new ByteArrayOutputStream();
    player =
        new PlayerControlProvider(
            side, "ratplayer", CrossPlayLanguage.JAVA, null, classes, output, false);
    TeamControlProvider providers = new TeamControlProvider();
    providers.registerControlProvider(side, player);
    providers.registerControlProvider(side.opponent(), enemy);
    providers.registerControlProvider(
        Team.NEUTRAL,
        new NullControlProvider() {
          @Override
          public void runRobot(InternalRobot robot) {
            MapLocation target = KING.add(Direction.NORTHEAST);
            if (robot.getController().getBackstabbingTeam() == null
                && robot.getLocation().isAdjacentTo(target)) {
              // Script the engine's scratch damage while holding the cat's ordinary AI actions.
              robot.scratch(target);
            }
          }
        });
    RobotInfo[] withCat = Arrays.copyOf(bodies, bodies.length + 1);
    withCat[bodies.length] = body(5, Team.NEUTRAL, UnitType.CAT, cat, Direction.SOUTHWEST);
    ArrayList<Integer> catIds = new ArrayList<>();
    catIds.add(5);
    ArrayList<int[]> waypoints = new ArrayList<>();
    waypoints.add(new int[] {cat.x + cat.y * 20});
    int tiles = 20 * 20;
    LiveMap map =
        new LiveMap(
            20,
            20,
            new MapLocation(0, 0),
            6147,
            100,
            "KingDefenseFixture",
            MapSymmetry.ROTATIONAL,
            new boolean[tiles],
            new boolean[tiles],
            new boolean[tiles],
            new int[tiles],
            catIds,
            waypoints,
            withCat);
    GameInfo info =
        new GameInfo(
            "ratplayer",
            CrossPlayLanguage.JAVA,
            "ratplayer",
            classes,
            "ratplayer",
            CrossPlayLanguage.JAVA,
            "ratplayer",
            classes,
            new String[] {map.getMapName()},
            null,
            false);
    GameMaker maker = new GameMaker(info, null, false);
    maker.makeGameHeader();
    world = new GameWorld(map, providers, maker.getMatchMaker());
    for (InternalRobot king : world.getAllRobots(side, 0)) {
      if (king.getType() == UnitType.RAT_KING) {
        king.setMovementCooldownTurns(1000);
        king.setActionCooldownTurns(1000);
      }
    }
  }

  private static RobotInfo body(
      int id, Team team, UnitType type, MapLocation loc, Direction direction) {
    return new RobotInfo(id, team, type, type.health, loc, direction, 0, 0, null);
  }

  private static String classes() {
    return RobotPlayer.class.getProtectionDomain().getCodeSource().getLocation().getPath();
  }

  private InternalRobot robot(int id) {
    return world.getObjectInfo().getRobotByID(id);
  }

  private void round(String scenario) {
    int next = world.getCurrentRound() + 1;
    world.runRound();
    assertEquals("Engine advanced one round", next, world.getCurrentRound());
    String log = output.toString(StandardCharsets.UTF_8);
    assertFalse(log, log.contains("Exception"));
    assertNotNull("Defending king survives", robot(1));
    assertNotNull("Expected worker survives", robot(2));
    for (InternalRobot robot : world.getAllRobots(defenders, 0)) {
      int used = robot.getBytecodesUsed();
      UnitType type = robot.getType();
      assertTrue(
          scenario + " robot " + robot.getID() + " full-turn bytecodes " + used,
          used > 0 && used < type.bytecodeLimit - 1000);
      if (type == UnitType.RAT_KING) {
        kingPeak = Math.max(kingPeak, used);
      } else {
        babyPeak = Math.max(babyPeak, used);
      }
    }
    System.out.printf("%s round=%d kingPeak=%d babyPeak=%d%n", scenario, next, kingPeak, babyPeak);
  }
}
