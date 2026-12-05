package com.cncverse.stremiobridge.state

import com.cncverse.stremiobridge.repo.getExtensionSetting
import com.cncverse.stremiobridge.repo.setExtensionSetting

/**
 * Turning the Stremio link (the Cloudflare tunnel and your fixed link) on by itself whenever the bridge starts: after a phone
 * restart too. ON unless the user turned it off in Settings › Keep running.
 */
object AutoStart {
    private const val KEY_STREMIO = "KEY_AUTO_STREMIO_LINK"

    var stremioLink: Boolean
        get() = getExtensionSetting(KEY_STREMIO) != "false"
        set(v) = setExtensionSetting(KEY_STREMIO, if (v) "true" else "false")
}
