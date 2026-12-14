/* SPDX-License-Identifier: GPL-3.0-only */
package org.telegram.ui;

final class MediaFeedPolicy {
    private MediaFeedPolicy() {}

    static boolean canAutoplay(boolean enabled, boolean dataSaver, boolean wifiOnly, boolean onWifi) {
        return enabled && !dataSaver && (!wifiOnly || onWifi);
    }

    static boolean matchesSource(long selectedDialog, long candidateDialog) {
        return selectedDialog == 0 || selectedDialog == candidateDialog;
    }
}
