package ratplayer;

import battlecode.common.Direction;
import battlecode.common.GameActionException;
import battlecode.common.MapLocation;
import battlecode.common.Message;
import battlecode.common.RobotController;
import battlecode.common.RobotInfo;
import battlecode.common.Team;
import battlecode.common.UnitType;

/** One-round local defense using the same packed tile format as formation squeaks. */
final class KingDefense {
  static final int DEFEND = 3 << 12;
  private static final int CALL_DISTANCE = 2;

  private KingDefense() {}

  static void call(RobotController rc) throws GameActionException {
    if (rc.getBackstabbingTeam() == null) {
      return;
    }
    Team opponent = rc.getTeam().opponent();
    MapLocation center = rc.getLocation();
    int kingRadius = UnitType.RAT_KING.size / 2;
    RobotInfo threat = null;
    int bestDistance = CALL_DISTANCE + 1;
    for (RobotInfo enemy : rc.senseNearbyRobots(-1, opponent)) {
      if (!isOpponentRat(enemy, opponent)) {
        continue;
      }
      MapLocation location = enemy.getLocation();
      int distance = Math.max(Math.abs(center.x - location.x), Math.abs(center.y - location.y));
      distance -= kingRadius + enemy.getType().size / 2;
      if (distance < 1 || distance > CALL_DISTANCE) {
        continue;
      }
      if (distance < bestDistance || (distance == bestDistance && winsTargetTie(enemy, threat))) {
        bestDistance = distance;
        threat = enemy;
      }
    }
    if (threat != null) {
      MapLocation location = threat.getLocation();
      int radius = threat.getType().size / 2;
      // Intersect the enemy footprint with our footprint expanded by the minimum gap.
      // Its lower corner is the nearest enemy tile with the lowest x, then lowest y.
      MapLocation tile =
          new MapLocation(
              Math.max(location.x - radius, center.x - kingRadius - bestDistance),
              Math.max(location.y - radius, center.y - kingRadius - bestDistance));
      rc.squeak(DEFEND | KingFormation.pack(tile));
    }
  }

  private static boolean winsTargetTie(RobotInfo enemy, RobotInfo threat) {
    return enemy.getHealth() < threat.getHealth()
        || (enemy.getHealth() == threat.getHealth() && enemy.getID() < threat.getID());
  }

  /** Chooses the freshest call, breaking ties by squared distance to its source and sender ID. */
  static MapLocation findCall(RobotController rc) {
    if (rc.getBackstabbingTeam() == null
        || rc.getRawCheese() > Config.RAW_CHEESE_MINIMUM
        || rc.isBeingCarried()
        || rc.isBeingThrown()) {
      return null;
    }
    MapLocation here = rc.getLocation();
    int now = rc.getRoundNum();
    Message best = null;
    int bestDistance = Integer.MAX_VALUE;
    for (Message message : rc.readSqueaks(-1)) {
      if (KingFormation.tagOf(message.getBytes()) != DEFEND
          || !KingFormation.isRecent(now, message)) {
        continue;
      }
      int distance = here.distanceSquaredTo(message.getSource());
      if (best == null
          || message.getRound() > best.getRound()
          || (message.getRound() == best.getRound()
              && (distance < bestDistance
                  || (distance == bestDistance && message.getSenderID() < best.getSenderID())))) {
        best = message;
        bestDistance = distance;
      }
    }
    return best == null ? null : KingFormation.unpack(best.getBytes());
  }

  /** Returns whether to skip normal movement. A successful bite uses the existing attack flag. */
  static boolean intercept(RobotController rc, MapLocation tile) throws GameActionException {
    if (BabyRat.hasCatResponse(rc)) {
      return false;
    }
    MapLocation here = rc.getLocation();
    Team opponent = rc.getTeam().opponent();
    boolean visible = rc.canSenseLocation(tile);
    if (visible && !isOpponentRat(rc.senseRobotAtLocation(tile), opponent)) {
      return false;
    }
    Direction face = here.directionTo(tile);
    if (face != Direction.CENTER && face != rc.getDirection() && rc.canTurn(face)) {
      rc.turn(face);
      visible = rc.canSenseLocation(tile);
      if (BabyRat.hasCatResponse(rc)
          || (visible && !isOpponentRat(rc.senseRobotAtLocation(tile), opponent))) {
        // Wandering would otherwise follow the heading set for the rejected call.
        return true;
      }
    }
    if (visible && bite(rc, tile)) {
      return false;
    }
    if (!rc.isMovementReady()) {
      return false;
    }
    Direction step = null;
    int bestDistance = here.distanceSquaredTo(tile);
    for (Direction direction : RobotPlayer.directions) {
      int distance = here.add(direction).distanceSquaredTo(tile);
      if (distance < bestDistance && rc.canMove(direction)) {
        step = direction;
        bestDistance = distance;
      }
    }
    if (step == null || !rc.canMove(step)) {
      return false;
    }
    rc.move(step);
    if (rc.canSenseLocation(tile)
        && isOpponentRat(rc.senseRobotAtLocation(tile), opponent)
        && !BabyRat.hasCatResponse(rc)) {
      bite(rc, tile);
    }
    return true;
  }

  private static boolean bite(RobotController rc, MapLocation tile) throws GameActionException {
    if (!rc.canAttack(tile, 0)) {
      return false;
    }
    rc.attack(tile, 0);
    BabyRat.attackedThisTurn = true;
    return true;
  }

  private static boolean isOpponentRat(RobotInfo robot, Team opponent) {
    return robot != null
        && robot.getTeam() == opponent
        && (robot.getType() == UnitType.BABY_RAT || robot.getType() == UnitType.RAT_KING);
  }
}
