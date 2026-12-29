package io.harnessdg.common.model;

import java.util.*;

public record Principal(
        long userId,
        String username,
        String displayName,
        boolean platformAdmin,
        String clientType,
        UUID sessionOrTokenId,
        String csrfToken,
        Long tokenWorkspaceId
) {
    public static final String ATTR = "principal";

    public boolean isSdk() {
        return "SDK".equals(clientType);
    }

    public boolean isWeb() {
        return "WEB".equals(clientType);
    }
}
