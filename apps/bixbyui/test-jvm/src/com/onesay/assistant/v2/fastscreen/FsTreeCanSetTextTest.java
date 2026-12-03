package com.onesay.assistant.v2.fastscreen;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

/** ★ exec-chain P9/B2：可输入判定（isEditable 或动作表里有 ACTION_SET_TEXT）。 */
public class FsTreeCanSetTextTest {

    @Test public void editableAlwaysSettable() {
        assertTrue(FsTree.canSetText(true, null));
        assertTrue(FsTree.canSetText(true, Collections.<Integer>emptyList()));
    }

    @Test public void setTextActionMakesItSettable() {
        assertTrue(FsTree.canSetText(false, Arrays.asList(0x100000, 0x200000)));
        assertTrue(FsTree.canSetText(false, Arrays.asList(0x200000)));
    }

    @Test public void otherActionsOnlyNotSettable() {
        assertFalse(FsTree.canSetText(false, null));
        assertFalse(FsTree.canSetText(false, Collections.<Integer>emptyList()));
        assertFalse(FsTree.canSetText(false, Arrays.asList(0x10, 0x100000)));
    }
}
