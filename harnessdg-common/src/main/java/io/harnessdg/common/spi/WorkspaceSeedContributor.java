package io.harnessdg.common.spi;

public interface WorkspaceSeedContributor {
    void onWorkspaceCreated(long workspaceId, Long creatorId);
}
