package ratplayer_sprint3;

import battlecode.common.GameActionException;
import battlecode.common.GameConstants;
import battlecode.common.MapLocation;
import battlecode.common.RobotController;

/** Shared king locations; IDs identify reusable registry slots, not engine robot IDs. */
final class KingRegistry {
  static final int CAPACITY = GameConstants.MAX_NUMBER_OF_RAT_KINGS;
  static final int FIRST_MINE_SLOT = 3 * CAPACITY;
  private static final int ROUND_BLOCK = 512;
  private static final int PENDING_ROUND_BLOCK = 4;
  private static final int COORDINATE_BLOCK = 64;

  private int id = -1;
  private int lastRound = -1;
  private int pendingStamp;
  private MapLocation lastCenter;

  int lastRound() {
    return lastRound;
  }

  static int slot(int id) {
    // Each king owns consecutive x, packed Y, and heartbeat slots in 0–14.
    return 3 * id;
  }

  int id() {
    return id;
  }

  boolean publish(RobotController rc) throws GameActionException {
    int round = rc.getRoundNum();
    if (id >= 0) {
      int slot = slot(id);
      int stamp = rc.readSharedArray(slot + 2);
      // A king that missed heartbeats must not overwrite a slot another king reclaimed.
      if (stamp > ROUND_BLOCK) {
        if (stamp != pendingStamp) {
          id = -1;
        }
      } else if (stamp != 0) {
        int packedY = rc.readSharedArray(slot + 1);
        if (decodeRound(stamp, packedY) != lastRound
            || lastCenter.x != rc.readSharedArray(slot)
            || lastCenter.y != packedY % COORDINATE_BLOCK) {
          id = -1;
        }
      }
    }
    if (id < 0) {
      // First publication claims the lowest free or expired ID; retain it while publishing.
      for (int candidate = 0; candidate < CAPACITY; candidate++) {
        if (available(rc, slot(candidate), round)) {
          id = candidate;
          break;
        }
      }
      if (id < 0) {
        return false;
      }
    }

    int slot = slot(id);
    MapLocation center = rc.getLocation();
    // Reserve the slot during a failed write without exposing a partial center. The pending stamp
    // stores the absolute round in four-round buckets, which fits alongside the committed stamps.
    int stamp = ROUND_BLOCK + 1 + round / PENDING_ROUND_BLOCK;
    rc.writeSharedArray(slot + 2, stamp);
    pendingStamp = stamp;
    rc.writeSharedArray(slot, center.x);
    // Split the round across packed Y and the commit stamp; stamp zero means unused.
    rc.writeSharedArray(slot + 1, center.y + COORDINATE_BLOCK * (round / ROUND_BLOCK));
    rc.writeSharedArray(slot + 2, round % ROUND_BLOCK + 1);
    pendingStamp = 0;
    lastRound = round;
    lastCenter = center;
    return true;
  }

  private static int decodeRound(int stamp, int packedY) {
    return packedY / COORDINATE_BLOCK * ROUND_BLOCK + stamp - 1;
  }

  private static boolean available(RobotController rc, int slot, int now)
      throws GameActionException {
    int stamp = rc.readSharedArray(slot + 2);
    if (stamp > ROUND_BLOCK) {
      int bucketStart = (stamp - ROUND_BLOCK - 1) * PENDING_ROUND_BLOCK;
      return now > bucketStart + PENDING_ROUND_BLOCK;
    }
    return stamp == 0 || !fresh(decodeRound(stamp, rc.readSharedArray(slot + 1)), now);
  }

  private static boolean fresh(int written, int now) {
    // A later-acting king may not have taken its turn yet.
    return written >= 0 && written <= now && now - written <= 1;
  }

  static MapLocation read(RobotController rc, int id, int round) throws GameActionException {
    return read(rc, id, round, true);
  }

  /** ID 0's center while its heartbeat is fresh. */
  static MapLocation readPrimary(RobotController rc) throws GameActionException {
    return read(rc, 0, rc.getRoundNum(), true);
  }

  /**
   * Cheese carriers deliver to the fresh king center closest to them (straight-line distance, not
   * route length). Scans every ID so a moved or newly promoted king is reconsidered each turn;
   * ties keep the lower ID. Returns null when no king has a valid record.
   */
  static MapLocation readNearest(RobotController rc) throws GameActionException {
    MapLocation origin = rc.getLocation();
    int round = rc.getRoundNum();
    MapLocation nearest = null;
    int nearestDistance = Integer.MAX_VALUE;
    for (int id = 0; id < CAPACITY; id++) {
      MapLocation center = read(rc, id, round);
      if (center == null) {
        continue;
      }
      int distance = origin.distanceSquaredTo(center);
      // Strictly smaller only, so equal distances keep the earlier (lower) ID.
      if (distance < nearestDistance) {
        nearest = center;
        nearestDistance = distance;
      }
    }
    return nearest;
  }

  private static MapLocation read(RobotController rc, int id, int round, boolean requireFresh)
      throws GameActionException {
    int slot = slot(id);
    int stamp = rc.readSharedArray(slot + 2);
    if (stamp == 0 || stamp > ROUND_BLOCK) {
      return null;
    }
    int packedY = rc.readSharedArray(slot + 1);
    if (requireFresh && !fresh(decodeRound(stamp, packedY), round)) {
      return null;
    }
    int x = rc.readSharedArray(slot);
    int y = packedY % COORDINATE_BLOCK;
    return x < rc.getMapWidth() && y < rc.getMapHeight() ? new MapLocation(x, y) : null;
  }
}
