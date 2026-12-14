/* SPDX-License-Identifier: GPL-3.0-only */
package org.telegram.ui;

import org.junit.Test;
import static org.junit.Assert.*;

public final class MediaFeedPolicyTest {
    @Test public void autoplayFollowsUserAndNetworkSettings() {
        assertTrue(MediaFeedPolicy.canAutoplay(true, false, true, true));
        assertTrue(MediaFeedPolicy.canAutoplay(true, false, false, false));
        assertFalse(MediaFeedPolicy.canAutoplay(true, false, true, false));
        assertFalse(MediaFeedPolicy.canAutoplay(true, true, false, true));
        assertFalse(MediaFeedPolicy.canAutoplay(false, false, false, true));
    }

    @Test public void filterUsesExactTelegramDialogId() {
        assertTrue(MediaFeedPolicy.matchesSource(0, -1234567890123L));
        assertTrue(MediaFeedPolicy.matchesSource(-1234567890123L, -1234567890123L));
        assertFalse(MediaFeedPolicy.matchesSource(-1234567890123L, -1234567890124L));
    }
}
