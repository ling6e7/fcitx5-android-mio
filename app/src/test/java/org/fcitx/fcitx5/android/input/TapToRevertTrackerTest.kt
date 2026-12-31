/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TapToRevertTrackerTest {

    private fun TapToRevertTracker.typeChars(
        chars: String,
        im: String = TapToRevertTracker.IM_PINYIN,
    ) {
        for (c in chars) {
            onComposeKey(c.toString(), states = 0u, code = 0, imUniqueName = im)
        }
    }

    @Test
    fun revertsMultiCharCommitAndRestoresKeysForSubsequentActions() {
        val tracker = TapToRevertTracker()
        tracker.typeChars("ghhh")
        tracker.onFcitxCommit(
            text = "骨灰盒",
            cursor = -1,
            imUniqueName = TapToRevertTracker.IM_PINYIN,
            appPackage = "com.example.editor",
            canRevertInField = true,
            nowMs = 1000L,
        )
        // Commit is immediately followed by Fcitx preedit clearing
        tracker.onPreeditCleared()

        val reverted = tracker.consumeIfEligible(
            enabled = true,
            isComposing = false,
            isRepeat = false,
            imUniqueName = TapToRevertTracker.IM_PINYIN,
            appPackage = "com.example.editor",
            canRevertInField = true,
            hasSelection = false,
            textBeforeCursor = "你好骨灰盒",
            nowMs = 1800L,
        )
        assertNotNull(reverted)
        assertEquals("骨灰盒", reverted!!.committedText)
        assertEquals(3, reverted.codePointCount)
        assertEquals("ghhh", reverted.keys.joinToString("") { it.act })

        // One-shot: second immediate consume returns null
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "com.example.editor",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "你好骨灰盒",
                nowMs = 1900L,
            )
        )

        // Restored keys allow choosing another candidate and reverting again
        tracker.onFcitxCommit(
            text = "个哈哈哈",
            cursor = -1,
            imUniqueName = TapToRevertTracker.IM_PINYIN,
            appPackage = "com.example.editor",
            canRevertInField = true,
            nowMs = 2500L,
        )
        val revertedAgain = tracker.consumeIfEligible(
            enabled = true,
            isComposing = false,
            isRepeat = false,
            imUniqueName = TapToRevertTracker.IM_PINYIN,
            appPackage = "com.example.editor",
            canRevertInField = true,
            hasSelection = false,
            textBeforeCursor = "个哈哈哈",
            nowMs = 3000L,
        )
        assertNotNull(revertedAgain)
        assertEquals("个哈哈哈", revertedAgain!!.committedText)
        assertEquals("ghhh", revertedAgain.keys.joinToString("") { it.act })
    }

    @Test
    fun respectsDisabledSwitchAndRepeatBackspace() {
        val tracker = TapToRevertTracker()
        tracker.typeChars("nihao")
        tracker.onFcitxCommit("你好", -1, TapToRevertTracker.IM_PINYIN, "pkg", true, 1000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = false,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkg",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "你好",
                nowMs = 1200L,
            )
        )

        tracker.typeChars("nihao")
        tracker.onFcitxCommit("你好", -1, TapToRevertTracker.IM_PINYIN, "pkg", true, 2000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = true,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkg",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "你好",
                nowMs = 2200L,
            )
        )
    }

    @Test
    fun ignoresSingleCharAndRawAsciiCommits() {
        val tracker = TapToRevertTracker()
        tracker.typeChars("ni")
        tracker.onFcitxCommit("你", -1, TapToRevertTracker.IM_PINYIN, "pkg", true, 1000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkg",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "你",
                nowMs = 1100L,
            )
        )

        tracker.typeChars("hello")
        tracker.onFcitxCommit("hello", -1, TapToRevertTracker.IM_PINYIN, "pkg", true, 2000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkg",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "hello",
                nowMs = 2100L,
            )
        )
    }

    @Test
    fun rejectsExpiredOrMismatchedEditorState() {
        val tracker = TapToRevertTracker()
        tracker.typeChars("nihao")
        tracker.onFcitxCommit("你好", -1, TapToRevertTracker.IM_PINYIN, "pkgA", true, 1000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkgA",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "你好",
                nowMs = 1000L + TapToRevertTracker.REVERT_TTL_MS + 1L,
            )
        )

        // Text before cursor mismatch
        tracker.typeChars("nihao")
        tracker.onFcitxCommit("你好", -1, TapToRevertTracker.IM_PINYIN, "pkgA", true, 5000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkgA",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "别的词",
                nowMs = 5200L,
            )
        )

        // Null surrounding text
        tracker.typeChars("nihao")
        tracker.onFcitxCommit("你好", -1, TapToRevertTracker.IM_PINYIN, "pkgA", true, 6000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkgA",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = null,
                nowMs = 6200L,
            )
        )
    }

    @Test
    fun handlesComposingBackspaceWithAccentedPinyinAndHanziPrefix() {
        val tracker = TapToRevertTracker()
        tracker.typeChars("hahahax")
        // Tone-marked preedit (e.g. "hā hā hā x") is Latin, not Hanzi partial selection
        tracker.onComposingBackspace("hā hā hā x")
        tracker.onFcitxCommit("哈哈哈", -1, TapToRevertTracker.IM_PINYIN, "pkg", true, 1000L)

        val reverted = tracker.consumeIfEligible(
            enabled = true,
            isComposing = false,
            isRepeat = false,
            imUniqueName = TapToRevertTracker.IM_PINYIN,
            appPackage = "pkg",
            canRevertInField = true,
            hasSelection = false,
            textBeforeCursor = "哈哈哈",
            nowMs = 1500L,
        )
        assertNotNull(reverted)
        assertEquals("hahaha", reverted!!.keys.joinToString("") { it.act })

        // Hanzi partial selection prefix safely taints to avoid key desync
        tracker.onEditorContextChanged()
        tracker.typeChars("woshizhong")
        tracker.onComposingBackspace("我是 zhong")
        tracker.onFcitxCommit("我是中", -1, TapToRevertTracker.IM_PINYIN, "pkg", true, 2000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkg",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "我是中",
                nowMs = 2200L,
            )
        )
    }

    @Test
    fun supportsShuangpinSemicolonAndClearsOnSecondCommit() {
        val tracker = TapToRevertTracker()
        tracker.typeChars("q;q;", im = TapToRevertTracker.IM_SHUANGPIN)
        tracker.onFcitxCommit("轻轻", -1, TapToRevertTracker.IM_SHUANGPIN, "pkg", true, 1000L)
        val reverted = tracker.consumeIfEligible(
            enabled = true,
            isComposing = false,
            isRepeat = false,
            imUniqueName = TapToRevertTracker.IM_SHUANGPIN,
            appPackage = "pkg",
            canRevertInField = true,
            hasSelection = false,
            textBeforeCursor = "轻轻",
            nowMs = 1200L,
        )
        assertNotNull(reverted)
        assertEquals("q;q;", reverted!!.keys.joinToString("") { it.act })

        // Commit word followed by punctuation clears pending revert
        tracker.onEditorContextChanged()
        tracker.typeChars("nihao")
        tracker.onFcitxCommit("你好", -1, TapToRevertTracker.IM_PINYIN, "pkg", true, 2000L)
        tracker.onFcitxCommit("，", -1, TapToRevertTracker.IM_PINYIN, "pkg", true, 2005L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_PINYIN,
                appPackage = "pkg",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "你好，",
                nowMs = 2100L,
            )
        )
    }

    @Test
    fun supportsRimeRevertAndSemicolonShuangpin() {
        val tracker = TapToRevertTracker()
        tracker.typeChars("wusong", im = TapToRevertTracker.IM_RIME)
        tracker.onFcitxCommit("雾凇", -1, TapToRevertTracker.IM_RIME, "pkg", true, 1000L)
        tracker.onPreeditCleared()

        val reverted = tracker.consumeIfEligible(
            enabled = true,
            isComposing = false,
            isRepeat = false,
            imUniqueName = TapToRevertTracker.IM_RIME,
            appPackage = "pkg",
            canRevertInField = true,
            hasSelection = false,
            textBeforeCursor = "测试雾凇",
            nowMs = 1500L,
        )
        assertNotNull(reverted)
        assertEquals("雾凇", reverted!!.committedText)
        assertEquals("wusong", reverted.keys.joinToString("") { it.act })

        // Rime double-pinyin schemes using ';'
        tracker.onEditorContextChanged()
        tracker.typeChars("q;q;", im = TapToRevertTracker.IM_RIME)
        tracker.onFcitxCommit("轻轻", -1, TapToRevertTracker.IM_RIME, "pkg", true, 2000L)
        val revertedSp = tracker.consumeIfEligible(
            enabled = true,
            isComposing = false,
            isRepeat = false,
            imUniqueName = TapToRevertTracker.IM_RIME,
            appPackage = "pkg",
            canRevertInField = true,
            hasSelection = false,
            textBeforeCursor = "轻轻",
            nowMs = 2300L,
        )
        assertNotNull(revertedSp)
        assertEquals("q;q;", revertedSp!!.keys.joinToString("") { it.act })

        // Raw English commit in Rime (e.g. rime-ice English dict) is still ignored
        tracker.onEditorContextChanged()
        tracker.typeChars("github", im = TapToRevertTracker.IM_RIME)
        tracker.onFcitxCommit("github", -1, TapToRevertTracker.IM_RIME, "pkg", true, 3000L)
        assertNull(
            tracker.consumeIfEligible(
                enabled = true,
                isComposing = false,
                isRepeat = false,
                imUniqueName = TapToRevertTracker.IM_RIME,
                appPackage = "pkg",
                canRevertInField = true,
                hasSelection = false,
                textBeforeCursor = "github",
                nowMs = 3100L,
            )
        )
    }
}
