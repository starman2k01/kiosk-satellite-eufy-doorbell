// SPDX-License-Identifier: Apache-2.0
package ks.eufydoorbell;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The latest doorbell picture of each doorbell, and the rule for showing one: only a recent picture, never an old one that
 * would pass for the person at the door now. A picture can take up to a minute to arrive after a press, so the call
 * screen opens at once with the support camera alone and adds the picture if it arrives; this class only answers
 * whether a picture is recent enough and keeps one per doorbell, so one doorbell's picture never replaces the other's.
 */
final class SnapshotBoard<T> {
    /** A remembered picture: the picture itself, its caption and when it was taken (epoch millis). */
    static final class Entry<T> {
        final T picture;
        final String caption;
        final long takenAt;

        Entry(T picture, String caption, long takenAt) {
            this.picture = picture;
            this.caption = caption;
            this.takenAt = takenAt;
        }
    }

    private final Map<String, Entry<T>> byDoorbell = new ConcurrentHashMap<>();

    /** Whether a picture taken at takenAt is still recent at now. */
    static boolean isRecent(long takenAt, long now, long maxAgeMillis) {
        return now - takenAt < maxAgeMillis;
    }

    void put(String doorbell, T picture, String caption, long takenAt) {
        byDoorbell.put(doorbell, new Entry<>(picture, caption, takenAt));
    }

    /** The doorbell's remembered picture if it is recent at now, else null: the call screen then shows the camera alone. */
    Entry<T> recent(String doorbell, long now, long maxAgeMillis) {
        Entry<T> entry = byDoorbell.get(doorbell);
        return entry != null && isRecent(entry.takenAt, now, maxAgeMillis) ? entry : null;
    }

    void clear() {
        byDoorbell.clear();
    }
}
