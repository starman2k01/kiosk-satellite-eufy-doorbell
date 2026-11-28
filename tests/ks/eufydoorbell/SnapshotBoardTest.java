// SPDX-License-Identifier: Apache-2.0
package ks.eufydoorbell;

/** The picture rule of the call screen: camera alone at the press, picture added when a recent one arrives. */
public final class SnapshotBoardTest {
    private static final long MINUTE = 60_000L;
    private static final long MAX_AGE = 15 * MINUTE;

    public static void main(String[] args) {
        staleOldPictureIsNotShownAtThePress();
        pictureThatArrivesWithinAMinuteIsShown();
        oneDoorbellsPictureDoesNotReplaceTheOthers();
        pictureExactlyAtTheLimitIsNotRecent();
        System.out.println("SnapshotBoardTest OK");
    }

    private static void staleOldPictureIsNotShownAtThePress() {
        SnapshotBoard<String> board = new SnapshotBoard<>();
        long now = 10_000 * MINUTE;
        board.put("gate", "yesterday's visitor", "Doorbell snapshot · 13:39", now - 20 * 60 * MINUTE);
        // The press: nothing recent, so the call screen shows the support camera alone, at once.
        check(board.recent("gate", now, MAX_AGE) == null, "an old picture must not pass for the person at the door now");
    }

    private static void pictureThatArrivesWithinAMinuteIsShown() {
        SnapshotBoard<String> board = new SnapshotBoard<>();
        long press = 10_000 * MINUTE;
        board.put("gate", "old", "old", press - 20 * 60 * MINUTE);
        check(board.recent("gate", press, MAX_AGE) == null, "camera alone at the press");
        // 40 seconds later the doorbell's own picture arrives.
        long arrival = press + 40_000;
        check(SnapshotBoard.isRecent(arrival, arrival, MAX_AGE), "a picture taken just now is recent");
        board.put("gate", "the visitor", "Doorbell snapshot · now", arrival);
        SnapshotBoard.Entry<String> shown = board.recent("gate", arrival, MAX_AGE);
        check(shown != null && shown.picture.equals("the visitor"), "the arriving picture is added to the call screen");
    }

    private static void oneDoorbellsPictureDoesNotReplaceTheOthers() {
        SnapshotBoard<String> board = new SnapshotBoard<>();
        long now = 10_000 * MINUTE;
        board.put("gate", "gate picture", "g", now - MINUTE);
        board.put("isla", "isla picture", "i", now - 2 * MINUTE);
        check(board.recent("gate", now, MAX_AGE).picture.equals("gate picture"), "gate keeps its own picture");
        check(board.recent("isla", now, MAX_AGE).picture.equals("isla picture"), "isla keeps its own picture");
        check(board.recent("back", now, MAX_AGE) == null, "a doorbell with no picture shows the camera alone");
        board.clear();
        check(board.recent("gate", now, MAX_AGE) == null, "cleared when the settings change");
    }

    private static void pictureExactlyAtTheLimitIsNotRecent() {
        long now = 10_000 * MINUTE;
        check(SnapshotBoard.isRecent(now - MAX_AGE + 1, now, MAX_AGE), "just inside the limit");
        check(!SnapshotBoard.isRecent(now - MAX_AGE, now, MAX_AGE), "at the limit it is old");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
