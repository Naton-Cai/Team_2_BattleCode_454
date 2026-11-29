package ratplayer;

import battlecode.common.Direction;
import battlecode.common.GameActionException;
import battlecode.common.MapInfo;
import battlecode.common.MapLocation;
import battlecode.common.RobotController;
import battlecode.common.RobotInfo;
import battlecode.common.Team;
import battlecode.common.UnitType;
import ratplayer.navigation.Navigation;

public class BabyRat {
  static BabyRole role;
  static MapLocation kingLoc = null;
  static MapLocation cheeseTile = null;
  static boolean pickedUpCheese = false;
  static boolean kingChecked = false;
  static boolean attackedThisTurn = false;

  // handles our BabyRat turn logic
  static void run(RobotController rc) throws GameActionException {
    KingFormation.assign(rc);
    if (role != null) {
      switch (role) {
        case CHOSEN:
          KingFormation.runChosen(rc);
          return;
        case FODDER:
          KingFormation.runFodder(rc);
          return;
      }
    }
    kingLoc = null;
    cheeseTile = null;
    pickedUpCheese = false;
    kingChecked = false;
    attackedThisTurn = false;

    int rawCheese = rc.getRawCheese();
    if (rawCheese > Config.RAW_CHEESE_MINIMUM) {
      updateRatKingLoc(rc);
      kingChecked = true;
      if (kingLoc != null && rc.canTransferCheese(kingLoc, rawCheese)) {
        rc.transferCheese(kingLoc, rawCheese);
      }
    }
    Trap.updateStartofBackStabbing(rc);
    pickUpCheese(rc);
    boolean intercepted = tryConfiguredActions(rc);
    boolean fled = respondToCats(rc);
    if (!fled && !intercepted) {
      move(rc);
    }
  }

  /**
   * Tries each action in {@link Config#BABY_ACTION_ORDER} and stops after the first success. An
   * omitted action does not run. Returns whether defense handled normal movement.
   */
  static boolean tryConfiguredActions(RobotController rc) throws GameActionException {
    boolean intercepted = false;
    Config.BabyAction[] actions = Config.BABY_ACTION_ORDER;
    for (int i = 0; i < actions.length; i++) {
      boolean acted = false;
      switch (actions[i]) {
        case ATTACK:
          MapLocation threat = intercepted ? null : KingDefense.findCall(rc);
          if (threat != null) {
            intercepted = KingDefense.intercept(rc, threat);
            if (attackedThisTurn) {
              return intercepted;
            }
          }
          // A defense turn can reveal a cat. Keep the fallback bite on cats in that case.
          acted = attack(rc, intercepted && hasCatResponse(rc));
          break;
        case TRAP:
          acted = Trap.placeTrap(rc);
          break;
        case DIG_DIRT:
          if (hasCatResponse(rc)) {
            break;
          }
          acted = digDirt(rc);
          break;
      }
      if (acted) {
        break;
      }
    }
    return intercepted;
  }

  /**
   * Bites an adjacent cat, or a rat after cooperation has ended.
   *
   * @return true if a bite was issued
   */
  static boolean attack(RobotController rc) throws GameActionException {
    return attack(rc, false);
  }

  private static boolean attack(RobotController rc, boolean catsOnly) throws GameActionException {
    boolean backstabbing = backstabbing(rc);
    boolean canBackstab = backstabbing;
    Direction direction = rc.getDirection();
    MapLocation center = rc.getLocation();
    MapLocation forward = center.add(direction);
    MapLocation left = center.add(direction.rotateLeft());
    MapLocation right = center.add(direction.rotateRight());
    MapLocation enemyKing = findEnemyKing(rc);
    if (enemyKing != null) {
      canBackstab |= inKingBiteRange(rc.getLocation(), enemyKing);
      // Prefer an attack tile in the opposing king's footprint. The cats-only fallback still
      // rejects this target after defense has already intercepted a threat.
      if (!catsOnly
          && (inKingFootprint(forward, enemyKing) && tryAttackAt(rc, forward, canBackstab, false)
              || inKingFootprint(left, enemyKing) && tryAttackAt(rc, left, canBackstab, false)
              || inKingFootprint(right, enemyKing)
                  && tryAttackAt(rc, right, canBackstab, false))) {
        attackedThisTurn = true;
        return true;
      }
    }
    // check starting from center, then left ,than right for targets.
    if (tryAttackAt(rc, forward, canBackstab, catsOnly)
        || tryAttackAt(rc, left, canBackstab, catsOnly)
        || tryAttackAt(rc, right, canBackstab, catsOnly)) {
      attackedThisTurn = true;
      return true;
    }

    return false;
  }

  /**
   * senses for enemy rat kings
   */
  static MapLocation findEnemyKing(RobotController rc) throws GameActionException {
    RobotInfo[] nearby = rc.senseNearbyRobots(-1, rc.getTeam().opponent());

    for (RobotInfo robot : nearby) {
      if (robot.getType() == UnitType.RAT_KING) {
        return robot.getLocation();
      }
    }
    return null;
  }

  /**
   * Applies {@link Config#BABY_CAT_RESPONSE_STRATEGY}. {@code true} means this method already moved.
   */
  static boolean respondToCats(RobotController rc) throws GameActionException {
    switch (Config.BABY_CAT_RESPONSE_STRATEGY) {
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
   * After a miss, places dirt toward the nearest visible cat and steps the other way.
   *
   * @return true if movement was handled by fleeing
   */
  static boolean biteThenBlockAndFlee(RobotController rc) throws GameActionException {
    RobotInfo cat = Cats.nearestVisibleCat(rc);
    if (cat == null || attackedThisTurn) {
      return false;
    }
    Cats.placeDirtTowardCat(rc, cat.getLocation());
    fleeFromCat(rc, cat.getLocation());
    return true;
  }

  /**
   * At or below {@link Config#BABY_CAT_FLEE_HEALTH}, places dirt toward the nearest cat and steps
   * the other way. A bite this turn does not suppress this policy.
   *
   * @return true if movement was handled by fleeing
   */
  static boolean blockAndFleeWhenLowHealth(RobotController rc) throws GameActionException {
    if (rc.getHealth() > Config.BABY_CAT_FLEE_HEALTH) {
      return false;
    }
    RobotInfo cat = Cats.nearestVisibleCat(rc);
    if (cat == null) {
      return false;
    }
    Cats.placeDirtTowardCat(rc, cat.getLocation());
    fleeFromCat(rc, cat.getLocation());
    return true;
  }

  /** One greedy step on the opposite heading from {@code catLocation}. */
  static void fleeFromCat(RobotController rc, MapLocation catLocation) throws GameActionException {
    Direction away = Cats.awayFrom(rc, catLocation);
    if (away == Direction.CENTER) {
      return;
    }
    Navigation.stepToward(rc, rc.getLocation().add(away), Config.PathingStrategy.GREEDY);
  }

  /**
   * A visible cat takes priority when the configured policy calls for a dirt block and escape.
   */
  static boolean hasCatResponse(RobotController rc) {
    switch (Config.BABY_CAT_RESPONSE_STRATEGY) {
      case BITE_THEN_BLOCK_AND_FLEE:
        return Cats.detectCats(rc).length > 0;
      case BLOCK_AND_FLEE_WHEN_LOW_HEALTH:
        return rc.getHealth() <= Config.BABY_CAT_FLEE_HEALTH && Cats.detectCats(rc).length > 0;
      case NONE:
      default:
        return false;
    }
  }

  /**
   * Digs the first adjacent in-cone dirt tile that is legal and leaves the dig cheese reserve.
   *
   * @return true if a dig was issued
   */
  static boolean digDirt(RobotController rc) throws GameActionException {
    return Dirt.digInVisionCone(rc);
  }

  private static boolean tryAttackAt(
      RobotController rc, MapLocation location, boolean backstabbing, boolean catsOnly)
      throws GameActionException {
    if (!rc.canSenseRobotAtLocation(location)) {
      return false;
    }
    RobotInfo target = rc.senseRobotAtLocation(location);
    if (target == null) {
      return false;
    }
    boolean isCat = target.getType() == UnitType.CAT;
    boolean isRat = target.getType() == UnitType.BABY_RAT || target.getType() == UnitType.RAT_KING;
    if (!isCat && (catsOnly || !backstabbing || !isRat || target.getTeam() == rc.getTeam())) {
      return false;
    }

    int cheeseToSpend = 0;
    if (isCat) {
      int maxCheese = backstabbing ? 3 : 7;
      cheeseToSpend = Math.min(maxCheese, rc.getRawCheese() + rc.getGlobalCheese());
    }
    if (!rc.canAttack(location, cheeseToSpend)) {
      return false;
    }
    rc.attack(location, cheeseToSpend);
    return true;
  }

  // handles our baby rat movement logic
  static void move(RobotController rc) throws GameActionException {
    int rawCheese = rc.getRawCheese();
    if (rawCheese > Config.RAW_CHEESE_MINIMUM) {
      if (!kingChecked) {
        updateRatKingLoc(rc);
        kingChecked = true;
      }
      if (kingLoc != null) {
        Navigation.stepToward(rc, kingLoc, Config.BABY_PATH_TO_KING_STRATEGY);
        return;
      }
    }
    if (Config.BABY_HUNT_IN_BACKSTAB && backstabbing(rc)) {
      MapLocation enemyKing = nearestVisibleEnemyKing(rc);
      if (enemyKing != null) {
        if (!inKingBiteRange(rc.getLocation(), enemyKing)) {
          Navigation.stepToward(rc, enemyKing, Config.BABY_PATH_TO_ENEMY_KING_STRATEGY);
        }
        return;
      }
    }
    if (cheeseTile != null && !pickedUpCheese) {
      Navigation.stepToward(rc, cheeseTile, Config.BABY_PATH_TO_CHEESE_STRATEGY);
      return;
    }
    wander(rc);
  }

  /**
   * Cooperation has ended, or this team's scheduled backstab round has arrived. Shared by bite
   * targeting and enemy-king hunt.
   */
  static boolean backstabbing(RobotController rc) {
    return rc.getBackstabbingTeam() != null || rc.getRoundNum() >= Config.BACKSTAB_ROUND;
  }

  /**
   * Nearest opposing king in this turn's vision cone. Equal squared distances keep the earlier
   * sense result.
   */
  static MapLocation nearestVisibleEnemyKing(RobotController rc) throws GameActionException {
    Team opponent = rc.getTeam().opponent();
    RobotInfo[] nearby = rc.senseNearbyRobots(-1, opponent);
    MapLocation origin = rc.getLocation();
    MapLocation nearest = null;
    int bestDistance = Integer.MAX_VALUE;
    for (int i = 0; i < nearby.length; i++) {
      if (nearby[i].getType() != UnitType.RAT_KING) {
        continue;
      }
      int distance = origin.distanceSquaredTo(nearby[i].getLocation());
      if (nearest == null || distance < bestDistance) {
        nearest = nearby[i].getLocation();
        bestDistance = distance;
      }
    }
    return nearest;
  }

  /**
   * True when a baby standing at {@code from} is already adjacent to a size-3 king's footprint.
   * Kings occupy Chebyshev ≤ 1 from center, so Chebyshev ≤ 2 is bite range (spec v1.2.6 p.10).
   */
  static boolean inKingBiteRange(MapLocation from, MapLocation kingCenter) {
    int dx = Math.abs(from.x - kingCenter.x);
    int dy = Math.abs(from.y - kingCenter.y);
    int chebyshev = Math.max(dx, dy);
    int kingRadius = (UnitType.RAT_KING.size - 1) / 2;
    return chebyshev <= 1 + kingRadius;
  }

  private static boolean inKingFootprint(MapLocation location, MapLocation kingCenter) {
    return Math.max(Math.abs(location.x - kingCenter.x), Math.abs(location.y - kingCenter.y)) <= 1;
  }

  /**
   * Closest visible tile that holds cheese. Equal distances keep the earlier sense result, which
   * preserves the engine's sense order.
   */
  static MapLocation closestVisibleCheese(RobotController rc) throws GameActionException {
    MapInfo[] infos = rc.senseNearbyMapInfos();
    MapLocation origin = rc.getLocation();
    MapLocation closest = null;
    int bestDistance = Integer.MAX_VALUE;
    for (int i = 0; i < infos.length; i++) {
      MapInfo info = infos[i];
      if (info.getCheeseAmount() <= 0) {
        continue;
      }
      MapLocation loc = info.getMapLocation();
      int distance = origin.distanceSquaredTo(loc);
      if (closest == null || distance < bestDistance) {
        closest = loc;
        bestDistance = distance;
      }
    }
    return closest;
  }

  /**
   * Selects a cheese pile using {@link Config#BABY_CHEESE_TARGET_STRATEGY}.
   */
  static MapLocation selectCheese(RobotController rc) throws GameActionException {
    switch (Config.BABY_CHEESE_TARGET_STRATEGY) {
      case NEAREST_VISIBLE:
      default:
        return closestVisibleCheese(rc);
    }
  }

  // Try to move forward one step.
  static void wander(RobotController rc) throws GameActionException {
    Navigation.resetFollow();
    if (rc.canMoveForward()) {
      rc.moveForward();
    } else {
      // If we can't move forward, try to turn a random direction.
      int randomDirection = RobotPlayer.rng.nextInt(8);
      Direction dir = RobotPlayer.directions[randomDirection];

      if (rc.canTurn(dir)) {
        rc.turn(dir);
      }
    }
  }

  // handles our cheese picking up logic
  static void pickUpCheese(RobotController rc) throws GameActionException {
    if (rc.getRawCheese() > Config.RAW_CHEESE_MINIMUM) {
      return;
    }
    cheeseTile = selectCheese(rc);
    if (cheeseTile != null && rc.canPickUpCheese(cheeseTile)) {
      rc.pickUpCheese(cheeseTile);
      pickedUpCheese = true;
    }
  }

  // Pick the nearest live king this turn; null (no valid king) falls back to normal movement.
  static void updateRatKingLoc(RobotController rc) throws GameActionException {
    kingLoc = KingRegistry.readNearest(rc);
  }
}
