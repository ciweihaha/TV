package com.fongmi.android.tv.playback.vod;

import androidx.media3.common.C;

import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.SkipSegment;

final class VodSkipPolicy {

    private VodSkipPolicy() {
    }

    static long startPositionMs(History history, Result result, long resumePositionMs) {
        long opening = history == null ? C.TIME_UNSET : history.getOpening();
        boolean autoSkip = History.isAutoSkip(opening);
        long position = Math.max(autoSkip ? C.TIME_UNSET : opening, resumePositionMs);
        if (result.hasPosition()) position = Math.max(position, result.getPosition());
        if (!autoSkip) return position;
        for (SkipSegment segment : result.getSkipSegments()) if (segment != null && segment.isOpening() && segment.isValid() && segment.getStart() == 0) position = Math.max(position, segment.getEnd());
        return position;
    }

    /**
     * Effective manual ending (credits) length. Values stored by older builds
     * can exceed the OP/ED limit (the +/- buttons had no cap) or even the
     * whole duration; clamp them so a bad stored value can never skip the
     * entire episode or disable skipping altogether.
     */
    static long effectiveEndingMs(History history, long durationMs) {
        if (history == null || durationMs <= 0) return 0;
        long ending = history.getEnding();
        if (ending <= 0) return 0;
        return Math.min(Math.min(ending, Constant.getOpEdLimit(durationMs)), durationMs / 2);
    }

    static boolean shouldSkipEnding(History history, long positionMs, long durationMs) {
        long ending = effectiveEndingMs(history, durationMs);
        return ending > 0 && positionMs >= 0 && positionMs >= durationMs - ending;
    }

    static SkipSegment activeSegment(History history, Result result, long positionMs) {
        if (positionMs < 0) return null;
        long opening = history == null ? C.TIME_UNSET : history.getOpening();
        long ending = history == null ? C.TIME_UNSET : history.getEnding();
        for (SkipSegment segment : result.getSkipSegments()) {
            if (segment == null || !segment.contains(positionMs)) continue;
            if (segment.isMiddle()) return segment;
            if (segment.isOpening() && History.isAutoSkip(opening)) return segment;
            if (segment.isEnding() && History.isAutoSkip(ending)) return segment;
        }
        return null;
    }
}
