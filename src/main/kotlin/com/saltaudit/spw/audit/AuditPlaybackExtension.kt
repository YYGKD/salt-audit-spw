package com.saltaudit.spw.audit

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.pf4j.Extension

@Extension
class AuditPlaybackExtension : PlaybackExtensionPoint {
    override fun onStateChanged(state: PlaybackExtensionPoint.State) {
        if (state == PlaybackExtensionPoint.State.Ended) {
            MainPlugin.activeInstance?.onTrackPlaybackEnded()
        }
    }
}
