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
  static final int DEFEND_CAT = 4 << 12;
  private static final int CALL_DISTANCE = 2;

  private KingDefense() {}

  static void call(RobotController rc) throws GameActionException {
    boolean backstabbing = rc.getBackstabbingTeam() != null;
    Team opponent = rc.getTeam().opponent();
    MapLocation center = rc.getLocation();
    int kingRadius = UnitType.RAT_KING.size / 2;
    RobotInfo threat = null;
    int bestDistance = CALL_DISTANCE + 1;
    for (RobotInfo enemy : rc.senseNearbyRobots(-1, backstabbing ? null : Team.NEUTRAL)) {
      UnitType type = enemy.getType();
      if (type != UnitType.CAT && !(backstabbing && isOpponentRat(enemy, opponent))) {
        continue;
      }
      MapLocation location = enemy.getLocation();
      // Engine 1.2.6 locates the 2x2 cat at its bottom-left tile.
      int below = (type.size - 1) / 2;
      int above = type.size / 2;
      int dx = Math.max(location.x - below - center.x, center.x - (location.x + above));
      int dy = Math.max(location.y - below - center.y, center.y - (location.y + above));
      int distance = Math.max(dx, dy) - kingRadius;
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
      int below = (threat.getType().size - 1) / 2;
      // Intersect the enemy footprint with our footprint expanded by the minimum gap.
      // Its lower corner is the nearest enemy tile with the lowest x, then lowest y.
      MapLocation tile =
          new MapLocation(
              Math.max(location.x - below, center.x - kingRadius - bestDistance),
              Math.max(location.y - below, center.y - kingRadius - bestDistance));
      int tag = threat.getType() == UnitType.CAT ? DEFEND_CAT : DEFEND;
      rc.squeak(tag | KingFormation.pack(tile));
    }
  }

  private static boolean winsTargetTie(RobotInfo enemy, RobotInfo threat) {
    return enemy.getHealth() < threat.getHealth()
        || (enemy.getHealth() == threat.getHealth() && enemy.getID() < threat.getID());
  }

  /** Chooses the freshest call, breaking ties by squared distance to its source and sender ID. */
  static Message findCall(RobotController rc) {
    if (rc.getRawCheese() > Config.RAW_CHEESE_MINIMUM
        || rc.isBeingCarried()
        || rc.isBeingThrown()) {
      return null;
    }
    MapLocation here = rc.getLocation();
    int now = rc.getRoundNum();
    boolean backstabbing = rc.getBackstabbingTeam() != null;
    Message best = null;
    int bestDistance = Integer.MAX_VALUE;
    for (Message message : rc.readSqueaks(-1)) {
      int tag = KingFormation.tagOf(message.getBytes());
      if ((tag != DEFEND_CAT && !(tag == DEFEND && backstabbing))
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
    return best;
  }

  /** Returns whether to skip normal movement. A successful bite uses the existing attack flag. */
  static boolean intercept(RobotController rc, Message call) throws GameActionException {
    boolean catCall = KingFormation.tagOf(call.getBytes()) == DEFEND_CAT;
    if (BabyRat.hasCatResponse(rc, catCall)) {
      return false;
    }
    MapLocation tile = KingFormation.unpack(call.getBytes());
    MapLocation here = rc.getLocation();
    Team opponent = rc.getTeam().opponent();
    boolean visible = rc.canSenseLocation(tile);
    if (visible && !matchesCall(rc.senseRobotAtLocation(tile), opponent, catCall)) {
      return false;
    }
    Direction face = here.directionTo(tile);
    if (face != Direction.CENTER && face != rc.getDirection() && rc.canTurn(face)) {
      rc.turn(face);
      visible = rc.canSenseLocation(tile);
      if (BabyRat.hasCatResponse(rc, catCall)
          || (visible && !matchesCall(rc.senseRobotAtLocation(tile), opponent, catCall))) {
        // Wandering would otherwise follow the heading set for the rejected call.
        return true;
      }
    }
    if (visible && bite(rc, tile, catCall)) {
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
        && matchesCall(rc.senseRobotAtLocation(tile), opponent, catCall)
        && !BabyRat.hasCatResponse(rc, catCall)) {
      bite(rc, tile, catCall);
    }
    return true;
  }

  private static boolean bite(RobotController rc, MapLocation tile, boolean catCall)
      throws GameActionException {
    int cheese = catCall ? BabyRat.catBiteCheese(rc, rc.getBackstabbingTeam() != null) : 0;
    if (!rc.canAttack(tile, cheese)) {
      return false;
    }
    rc.attack(tile, cheese);
    BabyRat.attackedThisTurn = true;
    return true;
  }

  private static boolean matchesCall(RobotInfo robot, Team opponent, boolean catCall) {
    return catCall
        ? robot != null && robot.getType() == UnitType.CAT
        : isOpponentRat(robot, opponent);
  }

  private static boolean isOpponentRat(RobotInfo robot, Team opponent) {
    return robot != null
        && robot.getTeam() == opponent
        && (robot.getType() == UnitType.BABY_RAT || robot.getType() == UnitType.RAT_KING);
  }
}
