package com.ghostchu.peerbanhelper.event.btn;

import com.ghostchu.peerbanhelper.util.ml.PeerScoringModel;
import org.jetbrains.annotations.Nullable;

public record BtnPeerScoringModelUpdateEvent(@Nullable PeerScoringModel model, @Nullable String version) {
}
