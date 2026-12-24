package com.cncverse.stremiobridge.plugin

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopupKindTest {
    private val texts = listOf("android.widget.LinearLayout", "android.widget.TextView", "android.widget.Button")
    private val page = texts + "android.webkit.WebView"

    @Test
    fun `a site check stays, an advert goes`() {
        assertTrue(PopupKind.isNeeded(listOf("com.phisher98.cf.CfWebViewDialog"), page))
        assertTrue(PopupKind.isNeeded(listOf("com.laddu100.AnidapCFDialog"), texts))
        assertTrue(PopupKind.isNeeded(listOf("android.app.AlertDialog"), page))
        assertTrue(PopupKind.isNeeded(listOf("com.allforu.CinebetixVerifyDialog"), texts))
        assertFalse(PopupKind.isNeeded(listOf("com.google.android.material.bottomsheet.BottomSheetDialog", "com.cncverse.donation.DonationDialogFragment"), texts))
        assertFalse(PopupKind.isNeeded(listOf("com.hindi.DesiExtensionPopup"), page))
        assertFalse(PopupKind.isNeeded(listOf("android.app.AlertDialog"), texts))
    }
}
