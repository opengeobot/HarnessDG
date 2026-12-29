package io.harnessdg;

import java.util.*;

record Principal(
        long userId,
        String username,
        String displayName,
        boolean platformAdmin,
        String clientType,
        UUID sessionOrTokenId,
        String csrfToken,
        Long tokenWorkspaceId
) {
    static final String ATTR = "principal";

    boolean isSdk() {
        return "SDK".equals(clientType);
    }

    boolean isWeb() {
        return "WEB".equals(clientType);
    }
}
