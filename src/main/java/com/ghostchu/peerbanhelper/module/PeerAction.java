package com.ghostchu.peerbanhelper.module;

import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.Getter;

@Getter
public enum PeerAction {
    @ApiField("No action requested")
    NO_ACTION(0, false, false),
    @ApiField("Ban the peer (allow permissive to skip this ban)")
    BAN_PERMISSIVE(1, false, false),
    @ApiField("Skip the peer (IP Rule) for permissive")
    SKIP_PERMISSIVE(2, false, false),
    @ApiField("Temporarily ban to disconnect the peer")
    BAN_FOR_DISCONNECT(3, true, true),
    @ApiField("Ban the peer (disallow permissive to skip this ban)")
    BAN(4, false, false),
    @ApiField("Skip enforcement for this peer (enforce skip)")
    SKIP_ENFORCE(5, false, false);
    private final int priority;
    private final boolean excludeFromReport;
    private final boolean excludeFromDisplay;

    PeerAction(int priority, boolean excludeFromReport, boolean excludeFromDisplay) {
        this.priority = priority;
        this.excludeFromReport = excludeFromReport;
        this.excludeFromDisplay = excludeFromDisplay;
    }

//    public static PeerAction fromValue(int value) {
//        for (PeerAction action : PeerAction.values()) {
//            if (action.priority == value) {
//                return action;
//            }
//        }
//        throw new IllegalArgumentException("Unknown PeerAction value: " + value);
//    }

}
