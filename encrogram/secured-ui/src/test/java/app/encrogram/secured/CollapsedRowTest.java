package app.encrogram.secured;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;

import app.encrogram.core.api.MessageStatus;
import app.encrogram.core.api.SecuredMessage;

/**
 * Review, 28 Nov 2026: the one predicate behind a collapsed row. The chat screen offers no reply (menu, swipe, selection
 * bar), forward or copy for it, and the mapper shows only our label. Plain JVM.
 * Run: {@code ./gradlew :encrogram-secured-ui:testDebugUnitTest --tests '*CollapsedRowTest'}.
 */
public class CollapsedRowTest {

    private static SecuredMessage row(boolean deleted, boolean blockedSender) {
        return new SecuredMessage(42L, 1L, false, "", 1_700_000_000_000L, MessageStatus.RECEIVED, null, false, deleted, false,
                false, false, Collections.emptyList(), null, null, null, null, false, Collections.emptyMap(), false, false,
                null, null, blockedSender);
    }

    @Test
    public void deletedAndBlockedMembersRowsAreCollapsed() {
        assertFalse(SecuredMessageMapper.isCollapsed(row(false, false)));
        assertTrue("deleted", SecuredMessageMapper.isCollapsed(row(true, false)));
        assertTrue("a blocked member's", SecuredMessageMapper.isCollapsed(row(false, true)));
        assertTrue(SecuredMessageMapper.isCollapsed(row(true, true)));
    }
}
