package ratplayer;

import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import battlecode.common.GameActionException;
import battlecode.common.GameActionExceptionType;
import battlecode.common.GameConstants;
import battlecode.common.MapInfo;
import battlecode.common.MapLocation;
import battlecode.common.RobotController;
import battlecode.common.RobotInfo;
import battlecode.common.TrapType;
import battlecode.common.UnitType;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;

/** Guard decisions use engine-consistent prices; engine tests establish actual population changes. */
public class RatKingSpawningTest {
  private RobotController rc;
  private final MapLocation candidate = new MapLocation(10, 12);

  @Before
  public void setUp() {
    Config.reset();
    rc = mock(RobotController.class);
    when(rc.isActionReady()).thenReturn(true);
    when(rc.getGlobalCheese()).thenReturn(Config.MIN_CHEESE_RESERVE + 40);
    when(rc.getCurrentRatCost()).thenReturn(40);
    when(rc.getLocation()).thenReturn(new MapLocation(10, 10));
    when(rc.getMapWidth()).thenReturn(21);
    when(rc.getMapHeight()).thenReturn(21);
    when(rc.canBuildRat(candidate)).thenReturn(true);
    // playTurn runs cat sensing before spawn; Mockito's default nearby-robot array is null.
    when(rc.senseNearbyRobots()).thenReturn(new RobotInfo[0]);
    RatKing.kingRegistry = new KingRegistry();
    RatKing.locationPublished = false;
    RatKing.resetHome();
    RobotPlayer.turnCount = 0;
    RobotPlayer.rng.setSeed(6147);
  }

  @After
  public void tearDown() {
    Config.reset();
  }

  @Test
  public void allowsEachPriceBelowCapAndChecksLegalityImmediately() throws Exception {
    // Prices for populations 0, 4, 8, and 12; each call attempts exactly one baby.
    for (int cost : new int[] {10, 20, 30, 40}) {
      setUp();
      when(rc.getCurrentRatCost()).thenReturn(cost);
      RatKing.spawnBabyRat(rc);
      InOrder order = inOrder(rc);
      order.verify(rc).canBuildRat(candidate);
      order.verify(rc).buildRat(candidate);
      order.verifyNoMoreInteractions();
      verify(rc, times(1)).buildRat(candidate);
    }
  }

  @Test
  public void preservesReserveAtEqualityAndRefusesOneBelow() throws Exception {
    // At the configured reserve, one less than reserve plus cost blocks; equality allows it.
    when(rc.getGlobalCheese())
        .thenReturn(Config.MIN_CHEESE_RESERVE + 39, Config.MIN_CHEESE_RESERVE + 40);
    RatKing.spawnBabyRat(rc);
    verify(rc, never()).buildRat(any());
    RatKing.spawnBabyRat(rc);
    verify(rc, times(1)).buildRat(candidate);
  }

  @Test
  public void stopsAtCapAndReplacesSeveralUnseenLossesOverLaterTurns() throws Exception {
    // Reaching the configured cap blocks recruitment; a later price drop permits replacements.
    when(rc.getGlobalCheese()).thenReturn(10000);
    int capCost = spawnCostForPopulation(Config.MAX_BABY_RATS);
    int belowCapCost = spawnCostForPopulation(Config.MAX_BABY_RATS - 1);
    when(rc.getCurrentRatCost())
        .thenReturn(
            capCost,
            capCost + GameConstants.BUILD_ROBOT_COST_INCREASE,
            belowCapCost,
            belowCapCost,
            capCost);
    RatKing.spawnBabyRat(rc);
    RatKing.spawnBabyRat(rc);
    verify(rc, never()).canBuildRat(any());
    RatKing.spawnBabyRat(rc);
    RatKing.spawnBabyRat(rc);
    RatKing.spawnBabyRat(rc);
    verify(rc, times(2)).buildRat(candidate);
  }

  @Test
  public void readinessAndBlockedCandidateReturnWithoutBuilding() throws Exception {
    // Cooldown skips even the price query. Blocked/off-map candidates use the same legality guard.
    when(rc.isActionReady()).thenReturn(false);
    RatKing.spawnBabyRat(rc);
    verify(rc, never()).getCurrentRatCost();
    when(rc.isActionReady()).thenReturn(true);
    when(rc.canBuildRat(candidate)).thenReturn(false);
    RatKing.spawnBabyRat(rc);
    verify(rc, never()).buildRat(any());
    when(rc.canBuildRat(candidate)).thenReturn(true);
    RatKing.spawnBabyRat(rc);
    verify(rc, times(1)).buildRat(candidate);
  }

  @Test
  public void adjacentFallbackFindsAnyLegalSpawnTile() throws Exception {
    // Arrange: only one fallback tile is legal; the north map-center heading is blocked.
    MapLocation[] fallbackTiles = {
      new MapLocation(11, 12),
      new MapLocation(9, 12),
      new MapLocation(12, 10),
      new MapLocation(8, 10),
      new MapLocation(12, 12),
      new MapLocation(8, 12),
      new MapLocation(12, 11),
      new MapLocation(8, 11),
      new MapLocation(12, 8),
      new MapLocation(8, 8),
      new MapLocation(12, 9),
      new MapLocation(8, 9),
      new MapLocation(11, 8),
      new MapLocation(9, 8),
      new MapLocation(10, 8)
    };
    for (int opening = 0; opening < fallbackTiles.length; opening++) {
      setUp();
      when(rc.canBuildRat(candidate)).thenReturn(false);
      when(rc.canBuildRat(fallbackTiles[opening])).thenReturn(true);
      RatKing.spawnBabyRat(rc);
      verify(rc).canBuildRat(candidate);
      verify(rc).buildRat(fallbackTiles[opening]);
      verify(rc, times(1)).buildRat(any());
    }
  }

  @Test
  public void triesTowardMapCenterBeforeNorthFallback() throws Exception {
    // Arrange: on a 22x22 map the center is northeast of the king; its spawn tile is legal.
    // Act: attempt one spawn. Assert: the center-facing tile is checked and built first.
    MapLocation northeast = new MapLocation(10, 10);
    when(rc.getLocation()).thenReturn(new MapLocation(8, 8));
    when(rc.getMapWidth()).thenReturn(22);
    when(rc.getMapHeight()).thenReturn(22);
    when(rc.canBuildRat(northeast)).thenReturn(true);

    RatKing.spawnBabyRat(rc);

    InOrder order = inOrder(rc);
    order.verify(rc).canBuildRat(northeast);
    order.verify(rc).buildRat(northeast);
    order.verifyNoMoreInteractions();
  }

  @Test
  public void diagonalHeadingChecksAdjacentFootprintTilesBeforeDistantRingTiles() throws Exception {
    // Arrange: northeast is the center heading but blocked; the adjacent southeast-edge ring tile
    // is legal and must be checked before the farther east or north alternatives.
    MapLocation northeast = new MapLocation(10, 10);
    MapLocation adjacentRingTile = new MapLocation(10, 9);
    when(rc.getLocation()).thenReturn(new MapLocation(8, 8));
    when(rc.getMapWidth()).thenReturn(22);
    when(rc.getMapHeight()).thenReturn(22);
    when(rc.canBuildRat(northeast)).thenReturn(false);
    when(rc.canBuildRat(adjacentRingTile)).thenReturn(true);

    // Act.
    RatKing.spawnBabyRat(rc);

    // Assert: spawn at the neighboring tile around the 3x3 footprint.
    InOrder order = inOrder(rc);
    order.verify(rc).canBuildRat(northeast);
    order.verify(rc).canBuildRat(adjacentRingTile);
    order.verify(rc).buildRat(adjacentRingTile);
    order.verifyNoMoreInteractions();
  }

  @Test
  public void allBlockedChecksSixteenFootprintAdjacentTilesWithoutBuilding() throws Exception {
    // A trapped king checks the north tile, adjacent NE/NW, E/W, then the rest of the footprint
    // ring.
    when(rc.canBuildRat(candidate)).thenReturn(false);
    RatKing.spawnBabyRat(rc);
    verify(rc, times(16)).canBuildRat(any());
    verify(rc, never()).buildRat(any());
  }

  @Test
  public void supportsEightZeroAndIndependentReserveLimits() throws Exception {
    // Seven babies have price 20; eight have price 30. Reserve changes require no logic edit.
    when(rc.getCurrentRatCost()).thenReturn(30, 20, 10, 20, 20);
    Config.MAX_BABY_RATS = 8;
    RatKing.spawnBabyRat(rc);
    verify(rc, never()).buildRat(any());
    RatKing.spawnBabyRat(rc);
    Config.MAX_BABY_RATS = 0;
    RatKing.spawnBabyRat(rc);
    Config.MAX_BABY_RATS = 8;
    Config.MIN_CHEESE_RESERVE = 900;
    when(rc.getGlobalCheese())
        .thenReturn(Config.MIN_CHEESE_RESERVE + 19, Config.MIN_CHEESE_RESERVE + 20);
    RatKing.spawnBabyRat(rc);
    RatKing.spawnBabyRat(rc);
    verify(rc, times(2)).buildRat(candidate);
  }

  @Test
  public void rejectsUnsupportedConfigWithoutActions() throws Exception {
    // Reject invalid experiments explicitly, rather than silently rounding the cap.
    for (int cap : new int[] {-4, 15, 17}) {
      Config.MAX_BABY_RATS = cap;
      assertThrows(IllegalArgumentException.class, () -> RatKing.spawnBabyRat(rc));
    }
    Config.MAX_BABY_RATS = Config.DEFAULT_MAX_BABY_RATS;
    Config.MIN_CHEESE_RESERVE = -1;
    assertThrows(IllegalArgumentException.class, () -> RatKing.spawnBabyRat(rc));
    verify(rc, never()).buildRat(any());
  }

  @Test
  public void pickupFundsSpawnDespiteMovementCooldownThroughCurrentTypeDispatch() throws Exception {
    // Arrange: king dispatch, movement cooling down, pickup raises global cheese to the spawn
    // reserve. No visible cats, so the cat policy does not consume the action. Act: one
    // playTurn. Assert: pickup, then spawn, and no forward step.
    when(rc.getType()).thenReturn(UnitType.RAT_KING);
    when(rc.getLocation()).thenReturn(new MapLocation(10, 10));
    when(rc.isMovementReady()).thenReturn(false);
    when(rc.getGlobalCheese()).thenReturn(Config.MIN_CHEESE_RESERVE + 39);
    MapLocation pile = new MapLocation(10, 11);
    when(rc.senseNearbyMapInfos())
        .thenReturn(
            new MapInfo[] {new MapInfo(pile, true, null, false, false, 1, TrapType.NONE, false)});
    when(rc.canPickUpCheese(pile)).thenReturn(true);
    doAnswer(
            invocation -> {
              when(rc.getGlobalCheese()).thenReturn(Config.MIN_CHEESE_RESERVE + 40);
              return null;
            })
        .when(rc)
        .pickUpCheese(pile);
    RobotPlayer.playTurn(rc);
    InOrder order = inOrder(rc);
    order.verify(rc).pickUpCheese(pile);
    order.verify(rc).getGlobalCheese();
    order.verify(rc).buildRat(candidate);
    verify(rc, never()).moveForward();
  }

  @Test
  public void buildFailureRecoversOnNextTurnWithoutDisablingSpawns() throws Exception {
    // Arrange: playTurn dispatch with no cats, first buildRat throws, second succeeds. Act: two
    // turns. Assert: both turns attempt the same spawn tile.
    when(rc.getType()).thenReturn(UnitType.RAT_KING);
    when(rc.getLocation()).thenReturn(new MapLocation(10, 10));
    when(rc.senseNearbyMapInfos()).thenReturn(new MapInfo[0]);
    org.mockito.Mockito.doThrow(
            new GameActionException(GameActionExceptionType.CANT_DO_THAT, "test spawn failure"))
        .doNothing()
        .when(rc)
        .buildRat(candidate);
    RobotPlayer.playTurn(rc);
    RobotPlayer.playTurn(rc);
    verify(rc, times(2)).buildRat(candidate);
  }

  private static int spawnCostForPopulation(int population) {
    return GameConstants.BUILD_ROBOT_BASE_COST
        + GameConstants.BUILD_ROBOT_COST_INCREASE
            * (population / GameConstants.NUM_ROBOTS_FOR_COST_INCREASE);
  }
}
