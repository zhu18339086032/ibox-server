package com.ibox.common;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 公告与推荐位监控状态缓存。
 */
@Component
public class AnnouncementStateCache {

    private static final long DEFAULT_TASK_ID = 0L;
    private static final int MAX_PURCHASED_ANNOUNCEMENTS = 256;

    /**
     * 最近公告 ID。
     */
    private final Map<Long, Long> latestAnnouncementIds = new ConcurrentHashMap<>();

    /** An account may submit at most one purchase for an announcement across all monitor tasks. */
    private final Map<Long, Set<Long>> claimedPurchaseAccounts = new LinkedHashMap<>();

    public synchronized boolean claimAnnouncementPurchase(Long announcementId, Long accountId) {
        if (announcementId == null || accountId == null) {
            return false;
        }
        Set<Long> accounts = claimedPurchaseAccounts.computeIfAbsent(announcementId, ignored -> new HashSet<>());
        boolean claimed = accounts.add(accountId);
        while (claimedPurchaseAccounts.size() > MAX_PURCHASED_ANNOUNCEMENTS) {
            claimedPurchaseAccounts.remove(claimedPurchaseAccounts.keySet().iterator().next());
        }
        return claimed;
    }

    public synchronized void releaseAnnouncementPurchase(Long announcementId, Long accountId) {
        Set<Long> accounts = claimedPurchaseAccounts.get(announcementId);
        if (accounts != null) {
            accounts.remove(accountId);
            if (accounts.isEmpty()) {
                claimedPurchaseAccounts.remove(announcementId);
            }
        }
    }

    public Long getLatestAnnouncementId(Long taskId) {
        return latestAnnouncementIds.get(taskId == null ? DEFAULT_TASK_ID : taskId);
    }

    public void setLatestAnnouncementId(Long taskId, Long announcementId) {
        if (announcementId != null) {
            latestAnnouncementIds.put(taskId == null ? DEFAULT_TASK_ID : taskId, announcementId);
        }
    }

    public void restoreLatestAnnouncementId(Long taskId, Long failedId, Long previousId) {
        if (failedId != null && previousId != null) {
            latestAnnouncementIds.replace(taskId == null ? DEFAULT_TASK_ID : taskId, failedId, previousId);
        }
    }

    /**
     * 推荐位已处理 ID，按监控任务隔离。
     */
    private final Map<Long, Set<Long>> recommendAreaSeenIds = new ConcurrentHashMap<>();

    public Set<Long> getOrCreateRecommendAreaSeenIds(Long taskId) {
        return recommendAreaSeenIds.computeIfAbsent(taskId, key -> ConcurrentHashMap.newKeySet());
    }

    public void clearRecommendAreaSeenIds(Long taskId) {
        if (taskId == null) {
            return;
        }
        recommendAreaSeenIds.remove(taskId);
    }
}
