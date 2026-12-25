package com.fongmi.android.tv.player.subtitle;

import android.net.Uri;

import androidx.annotation.Nullable;

/**
 * Minimal placeholder for the subtitle-translation feature that has not been
 * ported to this fork yet. PlaySpec only needs the Source key type to remember
 * translated subtitle configurations; the full upstream implementation (and
 * its service dependencies) will replace this class when the feature is ported.
 */
public final class SubtitleTranslation {

    public record Source(Uri uri, @Nullable EmbeddedSource embedded) {
    }

    public record EmbeddedSource(int trackNumber, String mimeType) {
    }
}
