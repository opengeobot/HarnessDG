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
        Long tokenWorkspaceId,
        Set<String> scopes,
        String actorType,
        Long actorTokenId,
        Long boundDatasetId,
        Long boundShareViewId,
        Long boundBranchId
) {
    public static final String ATTR = "principal";

    /** Backward-compatible 8-arg constructor for existing Web/SDK call sites. */
    public Principal(
            long userId,
            String username,
            String displayName,
            boolean platformAdmin,
            String clientType,
            UUID sessionOrTokenId,
            String csrfToken,
            Long tokenWorkspaceId
    ) {
        this(userId, username, displayName, platformAdmin, clientType, sessionOrTokenId, csrfToken,
                tokenWorkspaceId, Set.of(), "USER", null, null, null, null);
    }

    public boolean isSdk() {
        return "SDK".equals(clientType);
    }

    public boolean isWeb() {
        return "WEB".equals(clientType);
    }

    public boolean hasScope(String scope) {
        if (scopes == null || scopes.isEmpty()) return false;
        return scopes.contains("*") || scopes.contains(scope);
    }
}
