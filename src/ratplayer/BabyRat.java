package ratplayer;

import battlecode.common.Direction;
import battlecode.common.GameActionException;
import battlecode.common.MapInfo;
import battlecode.common.MapLocation;
import battlecode.common.Message;
import battlecode.common.RobotController;
import battlecode.common.RobotInfo;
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
          Message call = intercepted ? null : KingDefense.findCall(rc);
          if (call != null) {
            intercepted = KingDefense.intercept(rc, call);
            if (attackedThisTurn) {
              return intercepted;
            }
          }
          // A defense turn can reveal a cat. Keep the fallback bite on cats in that case.
          acted = attack(rc, intercepted && hasCatResponse(rc, false));
          break;
        case TRAP:
          acted = Trap.placeTrap(rc);
          break;
        case DIG_DIRT:
          if (hasCatResponse(rc, false)) {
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
    boolean backstabbing = rc.getBackstabbingTeam() != null;
    if (rc.getRoundNum() >= Config.BACKSTAB_ROUND) {
      backstabbing = true;
    }
    // a baby rat can attack the 3 tiles in front of it without having to turn so we should check
    // all 3 tiles for valid targets.
    Direction direction = rc.getDirection();
    MapLocation center = rc.getLocation();
    MapLocation forward = center.add(direction);
    MapLocation left = center.add(direction.rotateLeft());
    MapLocation right = center.add(direction.rotateRight());
    // check starting from center, then left ,than right for targets.
    if (tryAttackAt(rc, forward, backstabbing, catsOnly)
        || tryAttackAt(rc, left, backstabbing, catsOnly)
        || tryAttackAt(rc, right, backstabbing, catsOnly)) {
      attackedThisTurn = true;
      return true;
    }
    return false;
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
  static boolean hasCatResponse(RobotController rc, boolean targetingCat) {
    switch (Config.BABY_CAT_RESPONSE_STRATEGY) {
      case BITE_THEN_BLOCK_AND_FLEE:
        return !targetingCat && Cats.detectCats(rc).length > 0;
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

    int cheeseToSpend = isCat ? catBiteCheese(rc, backstabbing) : 0;
    if (!rc.canAttack(location, cheeseToSpend)) {
      return false;
    }
    rc.attack(location, cheeseToSpend);
    return true;
  }

  /** Uses the existing cat bite spend for the current cooperation state. */
  static int catBiteCheese(RobotController rc, boolean backstabbing) {
    return Math.min(backstabbing ? 3 : 7, rc.getRawCheese() + rc.getGlobalCheese());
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
    } else if (cheeseTile != null && !pickedUpCheese) {
      Navigation.stepToward(rc, cheeseTile, Config.BABY_PATH_TO_CHEESE_STRATEGY);
      return;
    }
    wander(rc);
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
