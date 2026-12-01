package ratplayer;

import battlecode.common.Clock;
import battlecode.common.Direction;
import battlecode.common.GameActionException;
import battlecode.common.GameConstants;
import battlecode.common.MapInfo;
import battlecode.common.MapLocation;
import battlecode.common.RobotController;
import battlecode.common.RobotInfo;
import battlecode.common.Team;
import battlecode.common.UnitType;
import ratplayer.navigation.Navigation;

public class RatKing {
  static KingRegistry kingRegistry = new KingRegistry();
  static boolean locationPublished;
  private static final Direction[] openDirections = new Direction[8];
  private static final int[] openWeights = new int[8];
  private static final int[] spawnRingOffsets = {
    1, -1, 4, -4, 2, -2, 3, -3, 5, -5, 6, -6, 7, -7, 8
  };

  // A bit per map tile records mine discoveries, not terrain or routes (spec v1.2.6 pp.6,18).
  private static final long[] seenMines = new long[GameConstants.MAP_MAX_HEIGHT];
  private static final long[] turnMines = new long[GameConstants.MAP_MAX_HEIGHT];
  private static final long[] escapeMines = new long[GameConstants.MAP_MAX_HEIGHT];
  private static final boolean[] openSteps = new boolean[8];
  // Full-turn engine fixtures measure the work remaining after this optional-navigation cutoff.
  private static final int NAVIGATION_BYTECODE_CUTOFF = 10000;
  static MapLocation home;
  static MapLocation deferredHome;
  static int stalledTurns;
  static int retryTurnsLeft;
  static int bestHomeDistance = Integer.MAX_VALUE;
  private static Direction followHeading;
  private static int followHitDistance;
  private static boolean escaping;
  private static MapLocation escapeHome;
  private static boolean handledCatsThisTurn;
  private static int targetKings = 0;
  static int emergencyKingRequestRound = -1;

  /**
   * The 16 tiles around a 3x3 king, clockwise from north. Each has Chebyshev distance 2 from the
   * center, which is {@link GameConstants#RAT_KING_ATTACK_DISTANCE_SQUARED} (spec v1.2.6 pp.24-25).
   */
  private static final int[] ATTACK_DX = {0, 1, 2, 2, 2, 2, 2, 1, 0, -1, -2, -2, -2, -2, -2, -1};

  private static final int[] ATTACK_DY = {2, 2, 2, 1, 0, -1, -2, -2, -2, -2, -2, -1, 0, 1, 2, 2};

  // handles our Rat King turn logic
  static void run(RobotController rc) throws GameActionException {
    KingFormation.watch(rc);
    handledCatsThisTurn = false;
    java.util.Arrays.fill(turnMines, 0);
    Trap.writeStartofBackStabbing(rc);
    // Refresh the heartbeat even when stationary so another king cannot reclaim this ID.
    if (!locationPublished || kingRegistry.lastRound() != rc.getRoundNum()) {
      updateLoc(rc);
    }
    validateHome(rc);
    identifyCheeseMines(rc);
    tryEmergencyKingSpawn(rc);
    // Give an endangered solo king's chosen birth the action and squeak slot before defense.
    boolean emergencySpawnPending = emergencyKingRequestRound >= 0 && KingFormation.requested();
    boolean emergencySpawned = emergencySpawnPending && spawnBabyRat(rc);
    // Snapshot before cat flee or home travel changes readiness; a successful step is preferred.
    boolean cannotFlee = cannotFlee(rc);
    boolean fled = respondToCats(rc);
    handledCatsThisTurn = fled;
    if (fled) {
      escaping = true;
      for (int y = 0; y < turnMines.length; y++) {
        escapeMines[y] |= turnMines[y];
      }
    } else {
      if (Clock.getBytecodeNum() < NAVIGATION_BYTECODE_CUTOFF) {
        if (escaping) {
          finishEscape(rc);
        }
        move(rc);
      }
    }
    pickUpCheese(rc);
    boolean attacked = false;
    if (cannotFlee && rc.getBackstabbingTeam() != null) {
      attacked = attackEnemyRat(rc);
    }
    if (!attacked && cannotFlee) {
      attacked = attackAdjacentCat(rc);
    }
    if (!emergencySpawnPending && !emergencySpawned && !fled && !attacked && !spawnBabyRat(rc)) {
      Dirt.digAroundKing(rc);
    }
    updateKingSpawn(rc);
    KingDefense.call(rc);
  }

  /** Fix the king target once at the spawn round, then keep requesting until it is met. */
  private static void updateKingSpawn(RobotController rc) throws GameActionException {
    if (rc.getRoundNum() == Config.KING_SPAWN_ROUND) {
      int kingLimit = GameConstants.MAX_NUMBER_OF_RAT_KINGS;
      if (rc.getRoundNum() > GameConstants.RAT_KING_CUTOFF_ROUND) {
        kingLimit = GameConstants.MAX_NUMBER_OF_RAT_KINGS_AFTER_CUTOFF;
      }
      targetKings = Math.min(kingLimit, rc.getGlobalCheese() / Config.ALLOCATED_CHEESE_PER_KING);
    }
    if (rc.getRoundNum() >= Config.KING_SPAWN_ROUND) {
      assessForKingSpawn(rc, targetKings);
    }
  }

  /**
   * Applies {@link Config#KING_CAT_RESPONSE_STRATEGY}. {@code true} means the policy handled this
   * turn, even if movement was blocked or cooling down; normal movement, spawning and digging skip.
   */
  static boolean respondToCats(RobotController rc) throws GameActionException {
    switch (Config.KING_CAT_RESPONSE_STRATEGY) {
      case BITE_THEN_BLOCK_AND_FLEE:
        return biteThenBlockAndFlee(rc);
      case BLOCK_AND_FLEE_WHEN_LOW_HEALTH:
        return blockAndFleeWhenLowHealth(rc);
      case NONE:
      default:
        return false;
    }
  }

  /**
   * Places dirt toward the nearest visible cat and steps the other way. This policy does not bite.
   * A later last-resort bite runs only when the king cannot step, place blocking dirt, or place a
   * cat trap.
   *
   * @return true if this policy handled movement
   */
  static boolean biteThenBlockAndFlee(RobotController rc) throws GameActionException {
    RobotInfo threat = nearestVisibleFleeThreat(rc);
    if (threat == null) {
      return false;
    }
    if (!locationPublished) {
      updateLoc(rc);
    }
    beginEscape(rc);
    Cats.placeDirtTowardCat(rc, threat.getLocation());
    fleeFromCat(rc, threat.getLocation());
    return true;
  }

  /**
   * At or below {@link Config#KING_CAT_FLEE_HEALTH}, places spawn-ring dirt toward the nearest cat
   * and steps the other way.
   *
   * @return true if this policy handled movement
   */
  static boolean blockAndFleeWhenLowHealth(RobotController rc) throws GameActionException {
    if (rc.getHealth() > Config.KING_CAT_FLEE_HEALTH) {
      return false;
    }
    RobotInfo threat = nearestVisibleFleeThreat(rc);
    if (threat == null) {
      return false;
    }
    if (!locationPublished) {
      updateLoc(rc);
    }
    beginEscape(rc);
    Cats.placeDirtTowardCat(rc, threat.getLocation());
    fleeFromCat(rc, threat.getLocation());
    return true;
  }

  /** Cats remain the normal flee target; during backstabbing, visible enemy rats also trigger flee. */
  private static RobotInfo nearestVisibleFleeThreat(RobotController rc) throws GameActionException {
    RobotInfo cat = Cats.nearestVisibleCat(rc);
    if (cat != null) {
      return cat;
    }
    if (rc.getBackstabbingTeam() == null && rc.getRoundNum() < Config.BACKSTAB_ROUND) {
      return null;
    }

    RobotInfo[] visible = rc.senseNearbyRobots(-1, rc.getTeam().opponent());
    MapLocation origin = rc.getLocation();
    RobotInfo nearest = null;
    int bestDistance = Integer.MAX_VALUE;
    for (int i = 0; i < visible.length; i++) {
      UnitType type = visible[i].getType();
      if (type != UnitType.BABY_RAT && type != UnitType.RAT_KING) {
        continue;
      }
      int distance = origin.distanceSquaredTo(visible[i].getLocation());
      if (nearest == null || distance < bestDistance) {
        nearest = visible[i];
        bestDistance = distance;
      }
    }
    return nearest;
  }

  /**
   * True when this king cannot take a step: movement is cooling down or every heading is illegal.
   */
  static boolean cannotFlee(RobotController rc) {
    if (!rc.isMovementReady()) {
      return true;
    }
    for (int i = 0; i < RobotPlayer.directions.length; i++) {
      if (rc.canMove(RobotPlayer.directions[i])) {
        return false;
      }
    }
    return true;
  }

  /**
   * Zero-cheese bite of the first clockwise enemy baby or king on the attack ring. Cats are left for
   * {@link #attackAdjacentCat}. Allies are ignored. Rechecks {@code canAttack} immediately before
   * the bite.
   *
   * @return true if a bite was issued
   */
  static boolean attackEnemyRat(RobotController rc) throws GameActionException {
    MapLocation center = rc.getLocation();
    Team us = rc.getTeam();
    for (int i = 0; i < ATTACK_DX.length; i++) {
      MapLocation location = center.translate(ATTACK_DX[i], ATTACK_DY[i]);
      if (!rc.canSenseRobotAtLocation(location)) {
        continue;
      }
      RobotInfo target = rc.senseRobotAtLocation(location);
      if (target == null) {
        continue;
      }
      UnitType type = target.getType();
      if (type != UnitType.BABY_RAT && type != UnitType.RAT_KING) {
        continue;
      }
      if (target.getTeam() == us) {
        continue;
      }
      if (!rc.canAttack(location, 0)) {
        continue;
      }
      rc.attack(location, 0);
      return true;
    }
    return false;
  }

  /**
   * Zero-cheese bite of the first clockwise cat on the attack ring. Runs only when no step is legal
   * and the spawn-ring tile toward that cat can take neither dirt nor a cat trap. A cat bite does
   * not end cooperation (spec v1.2.6 p. 23). Rechecks {@code canAttack} immediately before the bite.
   *
   * @return true if a bite was issued
   */
  static boolean attackAdjacentCat(RobotController rc) throws GameActionException {
    MapLocation center = rc.getLocation();
    for (int i = 0; i < ATTACK_DX.length; i++) {
      MapLocation location = center.translate(ATTACK_DX[i], ATTACK_DY[i]);
      if (!rc.canSenseRobotAtLocation(location)) {
        continue;
      }
      RobotInfo target = rc.senseRobotAtLocation(location);
      if (target == null || target.getType() != UnitType.CAT) {
        continue;
      }
      if (canBlockCat(rc, target.getLocation())) {
        continue;
      }
      if (!rc.canAttack(location, 0)) {
        continue;
      }
      rc.attack(location, 0);
      return true;
    }
    return false;
  }

  /**
   * True when the spawn-ring tile toward {@code catLocation} can take blocking dirt or a cat trap.
   * Either alternative suppresses the last-resort bite. This check does not place either one.
   */
  private static boolean canBlockCat(RobotController rc, MapLocation catLocation)
      throws GameActionException {
    MapLocation tile = Cats.blockingTile(rc, catLocation);
    if (tile == null) {
      return false;
    }
    return Dirt.canPlace(rc, tile) || rc.canPlaceCatTrap(tile);
  }

  /** One greedy step on the opposite heading from {@code catLocation}, then publish if moved. */
  static void fleeFromCat(RobotController rc, MapLocation catLocation) throws GameActionException {
    Direction away = Cats.awayFrom(rc, catLocation);
    if (away == Direction.CENTER) {
      return;
    }
    MapLocation origin = rc.getLocation();
    Navigation.stepToward(rc, origin.add(away), Config.PathingStrategy.GREEDY);
    if (!rc.getLocation().equals(origin)) {
      updateLoc(rc);
    }
  }

  // Pre-move sensing also runs while movement is cooling down.
  static void identifyCheeseMines(RobotController rc) throws GameActionException {
    // Read earlier committed records before this turn publishes simultaneous local discoveries.
    if (!escaping && home == null && deferredHome == null) {
      for (int i = 0; i < Config.MAX_CHEESE_MINES; i++) {
        MapLocation mine = CheeseMines.read(rc, i);
        if (mine != null && adoptHome(rc, mine)) {
          break;
        }
      }
    }
    observeMines(rc, rc.senseNearbyMapInfos());
  }

  private static void observeMines(RobotController rc, MapInfo[] infos) throws GameActionException {
    MapLocation first = null;
    MapLocation current = rc.getLocation();
    for (MapInfo info : infos) {
      if (!info.hasCheeseMine()) {
        continue;
      }
      MapLocation mine = info.getMapLocation();
      long bit = 1L << mine.x;
      seenMines[mine.y] |= bit;
      turnMines[mine.y] |= bit;
      if (escaping) {
        escapeMines[mine.y] |= bit;
      }
      CheeseMines.publish(rc, mine);
      if (!mine.equals(deferredHome) && nearer(current, mine, first) && !occupied(rc, mine)) {
        first = mine;
      }
    }
    if (!escaping && home == null && deferredHome == null && first != null) {
      adoptHome(rc, first);
    }
  }

  private static boolean nearer(MapLocation origin, MapLocation candidate, MapLocation selected) {
    if (selected == null) {
      return true;
    }
    int distance = origin.distanceSquaredTo(candidate);
    int previous = origin.distanceSquaredTo(selected);
    return distance < previous
        || (distance == previous
            && (candidate.x < selected.x
                || (candidate.x == selected.x && candidate.y < selected.y)));
  }

  private static boolean adoptHome(RobotController rc, MapLocation mine)
      throws GameActionException {
    if (occupied(rc, mine)) {
      return false;
    }
    home = mine;
    deferredHome = null;
    retryTurnsLeft = 0;
    stalledTurns = 0;
    bestHomeDistance = rc.getLocation().distanceSquaredTo(mine);
    followHeading = null;
    return true;
  }

  /**
   * True when another allied king's fresh center is within the home radius of {@code mine}. The
   * registry is the only map-wide view of other kings, so occupancy is proximity, not reservation.
   */
  static boolean occupied(RobotController rc, MapLocation mine) throws GameActionException {
    long radiusSquared = (long) Config.KING_HOME_RADIUS * Config.KING_HOME_RADIUS;
    int round = rc.getRoundNum();
    for (int id = 0; id < KingRegistry.CAPACITY; id++) {
      if (id == kingRegistry.id()) {
        continue;
      }
      MapLocation center = KingRegistry.read(rc, id, round);
      if (center != null && center.distanceSquaredTo(mine) <= radiusSquared) {
        return true;
      }
    }
    return false;
  }

  // A settled king keeps its home; only a traveling king yields, so two kings never evict each
  // other. Kings act sequentially, so the second arrival always sees the first one's center.
  private static void validateHome(RobotController rc) throws GameActionException {
    if (home != null
        && rc.getLocation().distanceSquaredTo(home)
            > (long) Config.KING_HOME_RADIUS * Config.KING_HOME_RADIUS
        && occupied(rc, home)) {
      home = null;
      deferredHome = null;
      followHeading = null;
      stalledTurns = 0;
    }
  }

  private static void beginEscape(RobotController rc) {
    if (!escaping) {
      escapeHome = home != null ? home : deferredHome;
      escaping = true;
    }
    home = null;
    deferredHome = null;
  }

  private static void finishEscape(RobotController rc) throws GameActionException {
    MapLocation current = rc.getLocation();
    MapLocation candidate = nearestLocalMine(rc, escapeMines, null);
    if (candidate != null
        && (escapeHome == null
            || current.distanceSquaredTo(candidate) < current.distanceSquaredTo(escapeHome))) {
      adoptHome(rc, candidate);
    }
    if (home == null && escapeHome != null) {
      adoptHome(rc, escapeHome);
    }
    if (home == null) {
      MapLocation alternative = alternativeHome(rc, null);
      if (alternative != null) {
        adoptHome(rc, alternative);
      }
    }
    java.util.Arrays.fill(escapeMines, 0);
    escapeHome = null;
    followHeading = null;
    escaping = false;
  }

  private static MapLocation nearestLocalMine(
      RobotController rc, long[] mines, MapLocation excluded) throws GameActionException {
    MapLocation current = rc.getLocation();
    MapLocation nearest = null;
    for (int y = 0; y < mines.length; y++) {
      long row = mines[y];
      while (row != 0) {
        MapLocation mine = new MapLocation(Long.numberOfTrailingZeros(row), y);
        if (!mine.equals(excluded) && nearer(current, mine, nearest) && !occupied(rc, mine)) {
          nearest = mine;
        }
        row &= row - 1;
      }
    }
    return nearest;
  }

  // Config fields are mutable (tests, tuning), so validate on each call rather than once.
  private static void validateNavigationConfig() {
    if (Config.KING_HOME_RADIUS < 0
        || Config.KING_STALL_TURNS <= 0
        || Config.KING_RETRY_TURNS <= 0) {
      throw new IllegalArgumentException(
          "King radius must be nonnegative and navigation delays positive");
    }
  }

  // Normal movement targets mines only; loose cheese never redirects the king.
  static void move(RobotController rc) throws GameActionException {
    validateNavigationConfig();
    if (!locationPublished) {
      updateLoc(rc);
    }
    validateHome(rc);
    // Cooldown and low optional-work budget are not evidence of an obstacle.
    if (!rc.isMovementReady() || Clock.getBytecodeNum() >= NAVIGATION_BYTECODE_CUTOFF) {
      return;
    }
    retryAlternative(rc);
    if (home == null) {
      exploreWhileHomeless(rc);
      return;
    }
    MapLocation current = rc.getLocation();
    int distance = current.distanceSquaredTo(home);
    if (distance <= (long) Config.KING_HOME_RADIUS * Config.KING_HOME_RADIUS) {
      stalledTurns = 0;
      bestHomeDistance = distance;
      followHeading = null;
      return;
    }
    // Account for improved distance from fleeing without counting flee/cooldown turns as stalls.
    if (distance < bestHomeDistance) {
      bestHomeDistance = distance;
      stalledTurns = 0;
    }
    Direction step = homeStep(rc, current, distance);
    if (step != null && turnOrStep(rc, step) && followHeading != null) {
      followHeading = step;
    }
    int after = rc.getLocation().distanceSquaredTo(home);
    if (after < bestHomeDistance) {
      bestHomeDistance = after;
      stalledTurns = 0;
    } else if (++stalledTurns >= Config.KING_STALL_TURNS) {
      deferHome(rc);
    }
  }

  private static void retryAlternative(RobotController rc) throws GameActionException {
    if (home == null && deferredHome != null) {
      MapLocation alternative = alternativeHome(rc, deferredHome);
      if (alternative != null) {
        adoptHome(rc, alternative);
      }
    }
  }

  private static Direction homeStep(RobotController rc, MapLocation current, int distance)
      throws GameActionException {
    Direction desired = current.directionTo(home);
    // Probe each heading once. Only the chosen action gets a final fresh legality check.
    for (int i = 0; i < RobotPlayer.directions.length; i++) {
      openSteps[i] = rc.canMove(RobotPlayer.directions[i]);
    }
    if (followHeading != null && distance < followHitDistance && openSteps[desired.ordinal()]) {
      followHeading = null;
    }
    if (followHeading == null) {
      if (openSteps[desired.ordinal()]) {
        return desired;
      }
      // Occupancy alone causes a bounded wait; do not enter terrain following for another robot.
      if (!terrainBlockedAround(rc, current.add(desired))) {
        return null;
      }
      followHitDistance = distance;
      followHeading = desired.rotateLeft().rotateLeft();
    }
    // Keep the obstacle on the right: start to the right of the last successful step.
    Direction probe = followHeading.rotateRight().rotateRight();
    for (int i = 0; i < 8; i++) {
      if (openSteps[probe.ordinal()]) {
        return probe;
      }
      probe = probe.rotateLeft();
    }
    return null;
  }

  /**
   * True when the 3x3 footprint centered on {@code destination} leaves the map or overlaps a sensed
   * wall. Fake TestRobotController answers onTheMap with a fixed flag, so bounds stay explicit.
   */
  static boolean terrainBlockedAround(RobotController rc, MapLocation destination)
      throws GameActionException {
    for (int dx = -1; dx <= 1; dx++) {
      for (int dy = -1; dy <= 1; dy++) {
        MapLocation tile = destination.translate(dx, dy);
        if (tile.x < 0
            || tile.y < 0
            || tile.x >= rc.getMapWidth()
            || tile.y >= rc.getMapHeight()
            || (rc.canSenseLocation(tile) && !rc.sensePassability(tile))) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Turn toward {@code direction}, or step forward when already facing it. Returns true only when
   * the king moved; the new center is published immediately.
   */
  static boolean turnOrStep(RobotController rc, Direction direction) throws GameActionException {
    if (direction != rc.getDirection()) {
      if (rc.canTurn(direction)) {
        rc.turn(direction);
      }
      return false;
    }
    if (!rc.canMoveForward()) {
      return false;
    }
    rc.moveForward();
    updateLoc(rc);
    return true;
  }

  private static void deferHome(RobotController rc) throws GameActionException {
    MapLocation previous = home;
    MapLocation alternative = alternativeHome(rc, previous);
    if (alternative != null) {
      adoptHome(rc, alternative);
    } else {
      home = null;
      deferredHome = previous;
      retryTurnsLeft = Config.KING_RETRY_TURNS;
      stalledTurns = 0;
      followHeading = null;
    }
  }

  private static MapLocation alternativeHome(RobotController rc, MapLocation previous)
      throws GameActionException {
    MapLocation alternative = nearestLocalMine(rc, seenMines, previous);
    for (int i = 0; i < Config.MAX_CHEESE_MINES; i++) {
      MapLocation mine = CheeseMines.read(rc, i);
      if (mine != null
          && !mine.equals(previous)
          && nearer(rc.getLocation(), mine, alternative)
          && !occupied(rc, mine)) {
        alternative = mine;
      }
    }
    return alternative;
  }

  /** Explore without a home; a deferred home is re-adopted once its retry interval elapses. */
  private static void exploreWhileHomeless(RobotController rc) throws GameActionException {
    explore(rc);
    if (deferredHome != null && --retryTurnsLeft == 0) {
      MapLocation retry = deferredHome;
      deferredHome = null;
      adoptHome(rc, retry);
    }
  }

  /** True when {@code loc} is within the search edge margin of any map border. */
  static boolean nearSearchEdge(MapLocation loc, int width, int height) {
    return loc.x <= Config.KING_SEARCH_EDGE_MARGIN
        || loc.y <= Config.KING_SEARCH_EDGE_MARGIN
        || width - 1 - loc.x <= Config.KING_SEARCH_EDGE_MARGIN
        || height - 1 - loc.y <= Config.KING_SEARCH_EDGE_MARGIN;
  }

  private static void explore(RobotController rc) throws GameActionException {
    Direction facing = rc.getDirection();
    MapLocation current = rc.getLocation();
    int width = rc.getMapWidth();
    int height = rc.getMapHeight();
    // Keep the original uniform fallback for an already selected home's retry interval.
    boolean initialSearch = deferredHome == null;
    boolean nearEdge = initialSearch && nearSearchEdge(current, width, height);
    // Doubled coordinates represent the exact center of even-sized maps without floats/objects.
    int centerDx = 2 * current.x - (width - 1);
    int centerDy = 2 * current.y - (height - 1);
    int distance = centerDx * centerDx + centerDy * centerDy;
    int forwardDx = centerDx + 2 * facing.dx;
    int forwardDy = centerDy + 2 * facing.dy;
    boolean forwardInward = forwardDx * forwardDx + forwardDy * forwardDy < distance;
    boolean forwardOpen = rc.canMoveForward();
    if (forwardOpen && (!nearEdge || forwardInward)) {
      rc.moveForward();
      updateLoc(rc);
      return;
    }

    int openCount = 0;
    int totalWeight = 0;
    for (Direction direction : RobotPlayer.directions) {
      if (direction == facing ? forwardOpen : rc.canMove(direction)) {
        int dx = centerDx + 2 * direction.dx;
        int dy = centerDy + 2 * direction.dy;
        int weight =
            initialSearch && dx * dx + dy * dy < distance ? Config.KING_SEARCH_INWARD_WEIGHT : 1;
        openDirections[openCount] = direction;
        openWeights[openCount++] = weight;
        totalWeight += weight;
      }
    }
    if (openCount == 0) {
      return;
    }
    int choice = RobotPlayer.rng.nextInt(totalWeight);
    for (int i = 0; i < openCount; i++) {
      choice -= openWeights[i];
      if (choice < 0) {
        turnOrStep(rc, openDirections[i]);
        return;
      }
    }
  }

  // handles our cheese picking up logic
  static void pickUpCheese(RobotController rc) throws GameActionException {
    // Re-sense after movement; pickup range includes tiles beyond the center.
    MapInfo[] infos = rc.senseNearbyMapInfos();
    observeMines(rc, infos);
    for (MapInfo info : infos) {
      MapLocation cheese = info.getMapLocation();
      if (info.getCheeseAmount() > 0 && rc.canPickUpCheese(cheese)) {
        rc.pickUpCheese(cheese);
      }
    }
  }

  /** Clears robot-local home state for independent controller scenarios. */
  static void resetHome() {
    home = null;
    deferredHome = null;
    stalledTurns = 0;
    retryTurnsLeft = 0;
    bestHomeDistance = Integer.MAX_VALUE;
    followHeading = null;
    escaping = false;
    escapeHome = null;
    handledCatsThisTurn = false;
    java.util.Arrays.fill(seenMines, 0);
    java.util.Arrays.fill(turnMines, 0);
    java.util.Arrays.fill(escapeMines, 0);
  }

  /** Request one chosen birth; it recruits six existing babies by squeak. Not yet called. */
  public static void requestKingFormation() {
    KingFormation.request();
  }

  /** Compare the target king count with the fresh shared-array records to dermine how many kings to spawn. */
  static void assessForKingSpawn(RobotController rc, int targetKings) throws GameActionException {
    int round = rc.getRoundNum();
    int currentKings = countActiveKings(rc, round);
    // Request at most one chosen birth per Turn interval until the target is reached.
    if (currentKings < targetKings
        && !KingFormation.requested()
        && rc.getRoundNum() % Config.KING_SPAWN_RATE == 0) {
      requestKingFormation();
    }
  }

  /**
   * Request a chosen birth immediately when the only active king is in danger and the team has
   * enough cheese to support two kings. The chosen still needs to form and become a king normally.
   */
  static boolean tryEmergencyKingSpawn(RobotController rc) throws GameActionException {
    int emergencyCheese = 400;
    if (rc.getHealth() > Config.KING_EMERGENCY_SPAWN_HEALTH
        || rc.getGlobalCheese() < emergencyCheese) {
      return false;
    }
    int round = rc.getRoundNum();
    int currentKings = countActiveKings(rc, round);
    if (currentKings != 1) {
      if (currentKings > 1) {
        emergencyKingRequestRound = -1;
      }
      return false;
    }
    if (KingFormation.requested()) {
      if (emergencyKingRequestRound < 0) {
        emergencyKingRequestRound = round;
      }
      return false;
    }
    if (emergencyKingRequestRound >= 0) {
      if (round - emergencyKingRequestRound <= Config.FORMATION_TIMEOUT_ROUNDS) {
        return false;
      }
      emergencyKingRequestRound = -1;
    }
    requestKingFormation();
    emergencyKingRequestRound = round;
    return true;
  }

  /** Count only fresh registry records so expired king slots do not block replacement. */
  private static int countActiveKings(RobotController rc, int round) throws GameActionException {
    int currentKings = 0;
    for (int id = 0; id < KingRegistry.CAPACITY; id++) {
      if (KingRegistry.read(rc, id, round) != null) {
        currentKings++;
      }
    }
    return currentKings;
  }

  // Ordinary births obey the population cap; requested formation births still obey the reserve.
  static boolean spawnBabyRat(RobotController rc) throws GameActionException {
    if (Config.MAX_BABY_RATS < 0
        || Config.MAX_BABY_RATS % GameConstants.NUM_ROBOTS_FOR_COST_INCREASE != 0
        || Config.MIN_CHEESE_RESERVE < 0) {
      throw new IllegalArgumentException(
          "Baby cap must be a nonnegative multiple of the cost step; reserve must be nonnegative");
    }
    if (!rc.isActionReady()) {
      return false;
    }
    // v1.2.6, spec p.14: price tracks living allied babies, including unseen losses.
    // shortcut: exact caps require multiples of four; arbitrary caps need population tracking.
    long stopPrice =
        GameConstants.BUILD_ROBOT_BASE_COST
            + (long) GameConstants.BUILD_ROBOT_COST_INCREASE
                * (Config.MAX_BABY_RATS / GameConstants.NUM_ROBOTS_FOR_COST_INCREASE);
    int cost = rc.getCurrentRatCost();
    if ((long) rc.getGlobalCheese() - cost < Config.MIN_CHEESE_RESERVE) {
      return false;
    }
    // Only the one requested chosen birth may exceed the ordinary cap.
    if (cost >= stopPrice && !KingFormation.requested()) {
      return false;
    }
    // Try the map-center heading first, then search nearby tiles around the king's 3x3 footprint.
    MapLocation center = rc.getLocation();
    Direction centerHeading =
        center.directionTo(new MapLocation(rc.getMapWidth() / 2, rc.getMapHeight() / 2));
    if (centerHeading == Direction.CENTER) {
      centerHeading = Direction.NORTH;
    }
    MapLocation ratSpawnLocation = center.translate(2 * centerHeading.dx, 2 * centerHeading.dy);
    if (rc.canBuildRat(ratSpawnLocation)) {
      rc.buildRat(ratSpawnLocation);
      KingFormation.born(rc, ratSpawnLocation);
      return true;
    }
    int headingIndex = spawnRingIndex(centerHeading);
    for (int offset : spawnRingOffsets) {
      int directionIndex = (headingIndex + offset + ATTACK_DX.length) % ATTACK_DX.length;
      ratSpawnLocation = center.translate(ATTACK_DX[directionIndex], ATTACK_DY[directionIndex]);
      if (rc.canBuildRat(ratSpawnLocation)) {
        rc.buildRat(ratSpawnLocation);
        KingFormation.born(rc, ratSpawnLocation);
        return true;
      }
    }
    return false;
  }

  private static int spawnRingIndex(Direction direction) {
    int targetX = 2 * direction.dx;
    int targetY = 2 * direction.dy;
    for (int i = 0; i < ATTACK_DX.length; i++) {
      if (ATTACK_DX[i] == targetX && ATTACK_DY[i] == targetY) {
        return i;
      }
    }
    return 0;
  }

  static void updateLoc(RobotController rc) throws GameActionException {
    locationPublished = false;
    locationPublished = kingRegistry.publish(rc);
  }
}
