package com.yesbee.nwtrack.auth;

import java.util.Set;

/** Supported custom-role workflows have fixed, bounded action permissions. */
public final class PadWorkflows {
    private PadWorkflows() {}
    public static final String PROCESS="PROCESS_EXECUTION", PREPARATION="PREPARATION_DISPATCH";
    public static final Set<String> PREPARATION_MODULES=Set.of("newstyle","lots","process","tags","storage","trolleys");
    public static Set<String> permissions(String workflow) {
        return PROCESS.equals(workflow)?Set.of("READ","OPERATE","QC","TRANSPORT","REPORTS"):Set.of("READ","CONFIGURE");
    }
}
