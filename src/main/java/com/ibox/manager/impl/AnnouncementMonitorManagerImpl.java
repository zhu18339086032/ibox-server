package com.ibox.manager.impl;

import com.alibaba.fastjson.JSONObject;
import com.fasterxml.jackson.core.type.TypeReference;
import com.ibox.client.IboxClient;
import com.ibox.common.AnnouncementStateCache;
import com.ibox.common.IboxAccountCache;
import com.ibox.common.MarketCollectionCache;
import com.ibox.constants.UrlConstant;
import com.ibox.entity.IboxAccountEntity;
import com.ibox.entity.IboxMonitorTaskConfigEntity;
import com.ibox.entity.MarketCollectionEntity;
import com.ibox.manager.AnnouncementMonitorManager;
import com.ibox.model.ProxyInfo;
import com.ibox.model.req.ibox.BatchPurchaseConsignmentOrdersReq;
import com.ibox.model.res.ibox.AnnouncementRes;
import com.ibox.model.res.ibox.HomeActivityAreaItemRes;
import com.ibox.model.res.ibox.HomeActivityAreaListRes;
import com.ibox.model.res.ibox.IboxApiResponse;
import com.ibox.model.res.ibox.IboxPageDataRes;
import com.ibox.model.res.ibox.OrderDetailRes;
import com.ibox.model.res.web.MatchedMarketCollectionRes;
import com.ibox.service.IboxProxyService;
import com.ibox.service.MarketCollectionService;
import com.ibox.utils.AnnouncementContentParser;
import com.ibox.utils.FeishuMessageUtil;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 公告与推荐位监控服务实现类。
 * 同时监控公告与推荐位事件，并在命中时触发购买尝试。
 */
@Slf4j
@Service
public class AnnouncementMonitorManagerImpl implements AnnouncementMonitorManager {

    /**
     * 公告监控一期策略使用的并发线程池。
     * 每个账号只发起 1 次下单，因此只需要承载账号级并发即可。
     */
    private final ExecutorService announcementPurchaseExecutor = Executors.newFixedThreadPool(8);

    @PreDestroy
    public void shutdownAnnouncementPurchaseExecutor() {
        announcementPurchaseExecutor.shutdownNow();
    }

    /**
     * 候选藏品允许下单的最小地板价。
     */
    private static final BigDecimal MIN_FLOOR_PRICE = new BigDecimal("150");

    /**
     * 首页推荐位固定 areaType。
     */
    private static final int RECOMMEND_AREA_TYPE = 1;

    /**
     * 从推荐位链接中提取商品组 ID。
     */
    private static final Pattern MARKET_LINK_ID_PATTERN = Pattern.compile("#/markets/(\\d+)(?:[?/#]|$)");

    /**
     * iBox API 客户端。
     */
    @Autowired
    private IboxClient iboxClient;

    /**
     * 市场藏品服务。
     */
    @Autowired
    private MarketCollectionService marketCollectionService;

    /**
     * 市场藏品缓存。
     */
    @Autowired
    private MarketCollectionCache marketCollectionCache;

    /**
     * 账号缓存。
     */
    @Autowired
    private IboxAccountCache iboxAccountCache;

    /**
     * 公告与推荐位状态缓存。
     */
    @Autowired
    private AnnouncementStateCache announcementStateCache;

    /**
     * 公告内容解析器。
     */
    @Autowired
    private AnnouncementContentParser announcementContentParser;

    /**
     * 代理服务。
     */
    @Autowired
    private IboxProxyService iboxProxyService;

    /**
     * 飞书通知工具。
     */
    @Autowired
    private FeishuMessageUtil feishuMessageUtil;

    /**
     * 轮询最新公告，并在匹配成功时尝试下单。
     * 首个可靠候选立即使用一个账号下单，剩余账号在正文解析后覆盖其他候选。
     * 每个账号对同一公告只提交一次购买请求。
     */
    @Override
    public void monitorLatestAnnouncement(IboxMonitorTaskConfigEntity config, List<IboxAccountEntity> availableAccounts) {
        long pollStartAt = System.nanoTime();
        long pollStartEpochMs = System.currentTimeMillis();
        IboxApiResponse<IboxPageDataRes<AnnouncementRes>> listResponse = iboxClient.get("", String.format(UrlConstant.ANNOUNCEMENT_LIST_URL, -1, 1, 1), null, new TypeReference<>() {
        }, iboxProxyService.getNextConfigProxy());
        long listCostMs = elapsedMs(pollStartAt);

        boolean hasListData = listResponse != null && listResponse.getData() != null
                && listResponse.getData().getList() != null && !listResponse.getData().getList().isEmpty();
        if (log.isDebugEnabled()) {
            log.debug("【公告监控耗时】轮询完成, taskId:{}, listStartEpochMs:{}, listCostMs:{}, responseCode:{}, latestId:{}",
                    config == null ? null : config.getId(), pollStartEpochMs, listCostMs,
                    listResponse == null ? null : listResponse.getCode(),
                    hasListData ? listResponse.getData().getList().getFirst().getId() : null);
        }
        if (!hasListData) {
            return;
        }
        AnnouncementRes latest = listResponse.getData().getList().getFirst();
        if (latest == null || latest.getId() == null) {
            return;
        }

        Long taskId = config == null ? null : config.getId();
        Long cachedLatestId = announcementStateCache.getLatestAnnouncementId(taskId);
        if (cachedLatestId == null) {
            announcementStateCache.setLatestAnnouncementId(taskId, latest.getId());
            return;
        }
//        log.info("【公告列表】公告UUID:{}, 标题:{}, 分类:{}", latest.getUuid(), latest.getTitle(), latest.getCategory() == null ? null : latest.getCategory().getName());
        if (latest.getId() <= cachedLatestId) {
            return;
        }
        log.info("【公告监控耗时】发现新公告, taskId:{}, announcementId:{}, previousId:{}, uuid:{}, listStartEpochMs:{}, listCostMs:{}",
                config == null ? null : config.getId(), latest.getId(), cachedLatestId, latest.getUuid(), pollStartEpochMs, listCostMs);
        announcementStateCache.setLatestAnnouncementId(taskId, latest.getId());

        String categoryName = latest.getCategory() == null ? null : latest.getCategory().getName();
        BigDecimal priceLimit = config != null ? config.getMaxPrice() : null;
        List<MatchedMarketCollectionRes> candidates = new ArrayList<>();
        Set<Long> seenCandidateIds = new LinkedHashSet<>();
        Set<Long> submittedAccountIds = new LinkedHashSet<>();
        List<Future<Boolean>> futures = new ArrayList<>();
        long detectionStartAt = System.nanoTime();

        // A title candidate can be sent while the detail request is still pending.
        for (String name : announcementContentParser.parseEarlyTitleCollectionNames(latest.getTitle(), categoryName)) {
            addAnnouncementCandidate(name, priceLimit, candidates, seenCandidateIds);
        }
        if (!candidates.isEmpty() && !availableAccounts.isEmpty()) {
            if (submitFirstAvailableAnnouncementPurchase(config, availableAccounts, candidates.getFirst(), latest,
                    pollStartAt, futures, submittedAccountIds)) {
                log.info("【公告监控耗时】标题候选提前提交, uuid:{}, candidateId:{}, sincePollStartMs:{}",
                        latest.getUuid(), candidates.getFirst().getId(), elapsedMs(pollStartAt));
            }
        }

        // 详情接口仍然先用首个账号视角拉取，一期不对“详情拉取账号”做更复杂拆分。
        IboxAccountEntity detailAccount = availableAccounts.getFirst();
        long detailStartAt = System.nanoTime();
        IboxApiResponse<AnnouncementRes> detailResponse = iboxClient.get(detailAccount.getBearerToken(), String.format(UrlConstant.ANNOUNCEMENT_DETAIL_URL, latest.getUuid()), null, AnnouncementRes.class);
        log.info("【公告监控耗时】公告详情返回, uuid:{}, detailCostMs:{}, sincePollStartMs:{}, hasData:{}",
                latest.getUuid(), elapsedMs(detailStartAt), elapsedMs(pollStartAt), detailResponse != null && detailResponse.getData() != null);
        if (detailResponse == null || detailResponse.getData() == null) {
            log.warn("【公告监控】公告详情为空, uuid:{}", latest.getUuid());
            if (futures.isEmpty() && candidates.isEmpty()) {
                announcementStateCache.restoreLatestAnnouncementId(taskId, latest.getId(), cachedLatestId);
                return;
            }
            submitRemainingAnnouncementPurchases(config, availableAccounts, candidates, latest, pollStartAt, futures, submittedAccountIds);
            awaitAnnouncementPurchases(latest, futures, detectionStartAt, pollStartAt);
            return;
        }

        AnnouncementRes detail = detailResponse.getData();
        long parseStartAt = System.nanoTime();
        Consumer<String> onName = name -> {
            if (addAnnouncementCandidate(name, priceLimit, candidates, seenCandidateIds)
                    && futures.isEmpty() && !availableAccounts.isEmpty()) {
                if (submitFirstAvailableAnnouncementPurchase(config, availableAccounts, candidates.getFirst(), latest,
                        pollStartAt, futures, submittedAccountIds)) {
                    log.info("【公告监控耗时】正文首个候选提前提交, uuid:{}, candidateId:{}, sincePollStartMs:{}",
                            latest.getUuid(), candidates.getFirst().getId(), elapsedMs(pollStartAt));
                }
            }
        };
        List<String> collectionNames = announcementContentParser.parseCollectionNamesIncrementally(latest.getTitle(), categoryName, detail.getContent(), onName);
        log.info("【公告监控耗时】公告解析完成, uuid:{}, parseCostMs:{}, nameCount:{}",
                latest.getUuid(), elapsedMs(parseStartAt), collectionNames == null ? 0 : collectionNames.size());
        if (CollectionUtils.isEmpty(collectionNames)) {
            log.warn("【公告监控】公告未解析出可用藏品, 公告UUID:{}", latest.getUuid());
        }
        log.info("【公告监控】候选尝试顺序（按公告解析顺序）:{}", candidates.stream().map(item -> item.getName() + "(" + formatPrice(item.getFloorPrice()) + ")").toList());
        log.info("【公告监控耗时】候选匹配完成, uuid:{}, candidateCount:{}, sincePollStartMs:{}",
                latest.getUuid(), candidates.size(), elapsedMs(pollStartAt));
        if (candidates.isEmpty()) {
            log.warn("【公告监控】未匹配到可下单藏品");
            return;
        }

        long assignmentStartAt = System.nanoTime();
        submitRemainingAnnouncementPurchases(config, availableAccounts, candidates, latest, pollStartAt, futures, submittedAccountIds);
        log.info("【公告监控耗时】账号分配完成, uuid:{}, assignmentCostMs:{}, assignmentCount:{}, sincePollStartMs:{}",
                latest.getUuid(), elapsedMs(assignmentStartAt), futures.size(), elapsedMs(pollStartAt));
        awaitAnnouncementPurchases(latest, futures, detectionStartAt, pollStartAt);
    }

    private void awaitAnnouncementPurchases(AnnouncementRes latest, List<Future<Boolean>> futures, long detectionStartAt, long pollStartAt) {
        if (futures.isEmpty()) {
            return;
        }
        int successCount = 0;
        for (Future<Boolean> future : futures) {
            try {
                if (Boolean.TRUE.equals(future.get())) {
                    successCount++;
                }
            } catch (Exception e) {
                log.error("【公告监控】账号并发下单任务执行异常", e);
            }
        }

        if (successCount == 0) {
            log.warn("【公告监控耗时】一期覆盖分配全部失败, uuid:{}, sinceDetectionMs:{}, totalCostMs:{}",
                    latest.getUuid(), elapsedMs(detectionStartAt), elapsedMs(pollStartAt));
            return;
        }
        log.info("【公告监控耗时】一期覆盖分配执行完成, uuid:{}, successCount:{}, sinceDetectionMs:{}, totalCostMs:{}",
                latest.getUuid(), successCount, elapsedMs(detectionStartAt), elapsedMs(pollStartAt));
    }

    private boolean addAnnouncementCandidate(String name, BigDecimal priceLimit, List<MatchedMarketCollectionRes> candidates, Set<Long> seenIds) {
        MarketCollectionEntity entity = marketCollectionCache.getByName(name);
        if (entity == null || entity.getId() == null || !seenIds.add(entity.getId())) {
            return false;
        }
        BigDecimal floorPrice = entity.getFloorPrice();
        if (!isPriceAcceptable(floorPrice, priceLimit)) {
            log.warn("【公告监控】藏品价格不满足条件，跳过: {}, floorPrice:{}, priceLimit:{}", name, floorPrice, priceLimit);
            return false;
        }
        MatchedMarketCollectionRes matched = new MatchedMarketCollectionRes();
        matched.setId(entity.getId());
        matched.setName(entity.getName());
        matched.setFloorPrice(floorPrice);
        candidates.add(matched);
        return true;
    }

    private boolean submitFirstAvailableAnnouncementPurchase(IboxMonitorTaskConfigEntity config, List<IboxAccountEntity> accounts,
                                                               MatchedMarketCollectionRes candidate, AnnouncementRes latest,
                                                               long pollStartAt, List<Future<Boolean>> futures, Set<Long> submittedAccountIds) {
        for (IboxAccountEntity account : accounts) {
            if (submitAnnouncementPurchase(config, account, candidate, latest, pollStartAt, futures, submittedAccountIds)) {
                return true;
            }
        }
        return false;
    }

    private void submitRemainingAnnouncementPurchases(IboxMonitorTaskConfigEntity config, List<IboxAccountEntity> accounts,
                                                        List<MatchedMarketCollectionRes> candidates, AnnouncementRes latest,
                                                        long pollStartAt, List<Future<Boolean>> futures, Set<Long> submittedAccountIds) {
        if (candidates.isEmpty()) {
            return;
        }
        for (int index = 0; index < accounts.size(); index++) {
            IboxAccountEntity account = accounts.get(index);
            if (!submittedAccountIds.contains(account.getId())) {
                submitAnnouncementPurchase(config, account, candidates.get(index % candidates.size()), latest,
                        pollStartAt, futures, submittedAccountIds);
            }
        }
    }

    private boolean submitAnnouncementPurchase(IboxMonitorTaskConfigEntity config, IboxAccountEntity account,
                                             MatchedMarketCollectionRes candidate, AnnouncementRes latest,
                                             long pollStartAt, List<Future<Boolean>> futures, Set<Long> submittedAccountIds) {
        if (submittedAccountIds.contains(account.getId())) {
            return false;
        }
        if (!announcementStateCache.claimAnnouncementPurchase(latest.getId(), account.getId())) {
            log.info("【公告监控】跳过重复下单, taskId:{}, announcementId:{}, accountId:{}",
                    config == null ? null : config.getId(), latest.getId(), account.getId());
            return false;
        }
        try {
            int purchaseCount = candidate.getFloorPrice() != null && candidate.getFloorPrice().compareTo(MIN_FLOOR_PRICE) <= 0 ? 9 : 4;
            BatchPurchaseConsignmentOrdersReq request = buildBatchPurchaseRequest(candidate.getId(), purchaseCount,
                    resolveMaxSinglePrice(candidate.getFloorPrice(), config == null ? null : config.getMaxPrice()),
                    resolvePaymentPlatformCode(account, config));
            log.info("【公告监控】准备分配账号下单, taskId:{}, accountId:{}, candidate:{}, candidateId:{}, requestMaxCount:{}, requestMaxSinglePrice:{}",
                    config == null ? null : config.getId(), account.getId(), candidate.getName(), candidate.getId(), request.getMaxCount(), request.getMaxSinglePrice());
            long queuedAt = System.nanoTime();
            futures.add(announcementPurchaseExecutor.submit(() -> tryPurchaseCandidate(account, latest, candidate, request, pollStartAt, queuedAt)));
            submittedAccountIds.add(account.getId());
            return true;
        } catch (RuntimeException e) {
            announcementStateCache.releaseAnnouncementPurchase(latest.getId(), account.getId());
            throw e;
        }
    }

    /**
     * 尝试购买单个候选藏品。
     */
    private boolean tryPurchaseCandidate(IboxAccountEntity account, AnnouncementRes latest, MatchedMarketCollectionRes matched, BatchPurchaseConsignmentOrdersReq req,
                                         long pollStartAt, long queuedAt) {
        long purchaseStartAt = System.nanoTime();
        log.info("【公告监控耗时】下单开始, uuid:{}, accountId:{}, candidateId:{}, queueWaitMs:{}, sincePollStartMs:{}",
                latest.getUuid(), account.getId(), matched.getId(), elapsedMs(queuedAt), elapsedMs(pollStartAt));
        IboxApiResponse<Map<String, Object>> purchaseResponse = submitBatchPurchase(account, req);
        log.info("【公告监控耗时】下单结束, uuid:{}, accountId:{}, candidateId:{}, purchaseCostMs:{}, sincePollStartMs:{}, req:{}",
                latest.getUuid(), account.getId(), matched.getId(), elapsedMs(purchaseStartAt), elapsedMs(pollStartAt), req);
        if (isPurchaseSuccess(purchaseResponse)) {
            String orderUuid = extractOrderUuid(purchaseResponse);
            long notifyStartAt = System.nanoTime();
            notifyOrderSuccess(account, latest, matched, orderUuid);
            log.info("【公告监控耗时】下单成功通知完成, uuid:{}, accountId:{}, candidate:{}, notifyCostMs:{}",
                    latest.getUuid(), account.getId(), matched.getName(), elapsedMs(notifyStartAt));
            return true;
        }
        if (purchaseResponse != null && purchaseResponse.getMessage() != null && purchaseResponse.getMessage().contains("未支付")) {
            long notifyStartAt = System.nanoTime();
            feishuMessageUtil.sendText(account.getAccountName() + ":有待支付订单", account.getId() + "buy", 3);
            log.info("【公告监控耗时】待支付通知完成, uuid:{}, accountId:{}, notifyCostMs:{}",
                    latest.getUuid(), account.getId(), elapsedMs(notifyStartAt));
        }
        log.info("【公告监控】下单失败, accountId:{}, candidate:{}, response:{}", account.getId(), matched.getName(), JSONObject.toJSONString(purchaseResponse));
        return false;
    }

    /**
     * 监控首页推荐位，新推荐位出现后尝试下单。
     * 推荐位逻辑暂时仍保留单账号模式，本次一期改造只针对公告监控。
     */
    @Override
    public void monitorRecommendArea(IboxMonitorTaskConfigEntity config, List<IboxAccountEntity> accounts) {
        long startAt = System.nanoTime();
        IboxAccountEntity account = iboxAccountCache.getDefaultAccount();
        if (account.getBearerToken() == null || account.getBearerToken().isBlank()) {
            throw new IllegalStateException("账号列表中不存在可用 token");
        }
        if (config == null || config.getId() == null) {
            throw new IllegalStateException("推荐位监控任务配置缺少任务ID");
        }

        long listStartAt = System.nanoTime();
        ProxyInfo nextConfigProxy = iboxProxyService.getNextConfigProxy();
        IboxApiResponse<HomeActivityAreaListRes> response = iboxClient.get("", String.format(UrlConstant.HOME_ACTIVITY_AREAS_URL, RECOMMEND_AREA_TYPE), null, HomeActivityAreaListRes.class, nextConfigProxy);
        long listCostMs = elapsedMs(listStartAt);
        boolean requestSucceeded = response != null && response.getCode() != null && response.getCode() == 0;
        try {
            if (response == null || response.getData() == null || response.getData().getList() == null || response.getData().getList().isEmpty()) {
                return;
            }
            List<HomeActivityAreaItemRes> list = response.getData().getList();
            Set<Long> seenIds = announcementStateCache.getOrCreateRecommendAreaSeenIds(config.getId());
            log.info("【推荐位监控】推荐位数量:{}", seenIds);
            if (seenIds.isEmpty()) {
                for (HomeActivityAreaItemRes item : list) {
                    if (item != null && item.getId() != null) {
                        seenIds.add(item.getId());
                    }
                }
                log.info("【推荐位监控】首次启动建立基线, taskId:{}, areaType:{}, baselineCount:{}, listCostMs:{}", config.getId(), RECOMMEND_AREA_TYPE, seenIds.size(), listCostMs);
                return;
            }

            List<HomeActivityAreaItemRes> newItems = new ArrayList<>();
            for (HomeActivityAreaItemRes item : list) {
                if (item == null || item.getId() == null || seenIds.contains(item.getId())) {
                    continue;
                }
                newItems.add(item);
            }
            if (newItems.isEmpty()) {
                return;
            }

            int purchaseCount = resolvePurchaseCount(config);
            Integer paymentPlatformCode = resolvePaymentPlatformCode(account, config);
            BigDecimal priceLimit = config.getMaxPrice();
            ensureMarketCacheLoaded();

            for (HomeActivityAreaItemRes item : newItems) {
                if (item.getId() != null) {
                    seenIds.add(item.getId());
                }
                String link = item.getLink();
                Long collectionGroupId = extractMarketCollectionGroupId(link);
                if (collectionGroupId == null) {
                    log.info("【推荐位监控】跳过非商品链接, taskId:{}, areaId:{}, link:{}, listCostMs:{}", config.getId(), item.getId(), link, listCostMs);
                    continue;
                }

                MarketCollectionEntity entity = marketCollectionCache.getById(collectionGroupId);
                BigDecimal maxSinglePrice = resolveRecommendAreaMaxSinglePrice(entity, priceLimit);
                String candidateName = entity == null || entity.getName() == null || entity.getName().isBlank() ? String.valueOf(collectionGroupId) : entity.getName();
                log.info("【推荐位监控】检测到新增推荐位, taskId:{}, areaId:{}, collectionId:{}, collectionName:{}, link:{}, listCostMs:{}", config.getId(), item.getId(), collectionGroupId, candidateName, link, listCostMs);

                BatchPurchaseConsignmentOrdersReq req = buildBatchPurchaseRequest(collectionGroupId, purchaseCount, maxSinglePrice.intValue(), paymentPlatformCode);
                long purchaseStartAt = System.nanoTime();
                IboxApiResponse<Map<String, Object>> purchaseResponse = submitBatchPurchase(account, req);
                long purchaseCostMs = elapsedMs(purchaseStartAt);
                if (isPurchaseSuccess(purchaseResponse)) {
                    String orderUuid = extractOrderUuid(purchaseResponse);
                    log.info("【推荐位监控耗时】taskId:{}, areaId:{}, collectionId:{}, purchaseCostMs:{}, totalCostMs:{}, result:success", config.getId(), item.getId(), collectionGroupId, purchaseCostMs, elapsedMs(startAt));
                    notifyRecommendAreaPurchaseSuccess(account, item, entity, orderUuid);
                    continue;
                }
                log.info("【推荐位监控】购买失败, taskId:{}, areaId:{}, collectionId:{}, purchaseCostMs:{}, response:{}", config.getId(), item.getId(), collectionGroupId, purchaseCostMs, JSONObject.toJSONString(purchaseResponse));
            }
        } finally {
            if (requestSucceeded) {
                sleepQuietly(300L);
            }
        }
    }

    @Override
    public void clearRecommendAreaState(Long taskId) {
        announcementStateCache.clearRecommendAreaSeenIds(taskId);
    }

    /**
     * 返回从给定起始时间到现在的毫秒耗时。
     */
    private long elapsedMs(long startAt) {
        return (System.nanoTime() - startAt) / 1_000_000;
    }

    /**
     * 检查地板价是否满足过滤条件。
     */
    private boolean isPriceAcceptable(BigDecimal floorPrice, BigDecimal priceLimit) {
        if (floorPrice == null) {
            return false;
        }
        return priceLimit == null || floorPrice.compareTo(priceLimit) <= 0;
    }

    /**
     * 计算批量购买请求中的单价上限。
     */
    private int resolveMaxSinglePrice(BigDecimal floorPrice, BigDecimal priceLimit) {
        if (floorPrice != null && floorPrice.compareTo(BigDecimal.ZERO) > 0) {
            return floorPrice.multiply(new BigDecimal("2")).intValue();
        }
        return priceLimit == null ? 0 : priceLimit.intValue();
    }

    /**
     * 计算推荐位监控场景下的单价上限。
     */
    private BigDecimal resolveRecommendAreaMaxSinglePrice(MarketCollectionEntity entity, BigDecimal priceLimit) {
        if (priceLimit != null) {
            return priceLimit;
        }
        if (entity != null && entity.getFloorPrice() != null && entity.getFloorPrice().compareTo(BigDecimal.ZERO) > 0) {
            return entity.getFloorPrice().multiply(new BigDecimal("1.7"));
        }
        return BigDecimal.ZERO;
    }

    /**
     * 解析当前请求应使用的支付平台编码。
     */
    private Integer resolvePaymentPlatformCode(IboxAccountEntity account, IboxMonitorTaskConfigEntity config) {
        return config != null && config.getPaymentPlatformCode() != null ? config.getPaymentPlatformCode() : (account.getDefaultPaymentPlatformCode() == null ? 30 : account.getDefaultPaymentPlatformCode());
    }

    /**
     * 解析当前任务的购买次数配置。
     */
    private int resolvePurchaseCount(IboxMonitorTaskConfigEntity config) {
        return config != null && config.getMaxCount() != null ? config.getMaxCount() : 4;
    }

    /**
     * 构建批量购买请求参数。
     */
    private BatchPurchaseConsignmentOrdersReq buildBatchPurchaseRequest(Long collectionGroupId, int purchaseCount, int maxSinglePrice, Integer paymentPlatformCode) {
        BatchPurchaseConsignmentOrdersReq req = new BatchPurchaseConsignmentOrdersReq();
        req.setDigitalCollectionGroupId(collectionGroupId);
        req.setMaxCount(purchaseCount);
        req.setMaxSinglePrice(maxSinglePrice);
        req.setPaymentPlatformCode(paymentPlatformCode);
        req.setLevel(-1);
        return req;
    }

    /**
     * 调用 iBox 批量购买接口提交下单请求。
     */
    private IboxApiResponse<Map<String, Object>> submitBatchPurchase(IboxAccountEntity account, BatchPurchaseConsignmentOrdersReq req) {
        return iboxClient.post(account.getBearerToken(), String.format(UrlConstant.BATCH_PURCHASE_CONSIGNMENT_ORDER_URL), req, new TypeReference<>() {
        });
    }

    /**
     * 判断批量购买接口是否返回成功下单结果。
     */
    private boolean isPurchaseSuccess(IboxApiResponse<Map<String, Object>> purchaseResponse) {
        return purchaseResponse != null && purchaseResponse.getCode() != null && purchaseResponse.getCode() == 0 && purchaseResponse.getData() != null && purchaseResponse.getData().get("orderId") != null;
    }

    /**
     * 从下单响应中提取订单号。
     */
    private String extractOrderUuid(IboxApiResponse<Map<String, Object>> purchaseResponse) {
        if (purchaseResponse == null || purchaseResponse.getData() == null || purchaseResponse.getData().get("orderId") == null) {
            return null;
        }
        return String.valueOf(purchaseResponse.getData().get("orderId"));
    }

    /**
     * 从推荐位链接中提取商品组 ID。
     */
    private Long extractMarketCollectionGroupId(String link) {
        if (!StringUtils.hasText(link)) {
            return null;
        }
        Matcher matcher = MARKET_LINK_ID_PATTERN.matcher(link);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 发送下单成功通知，并在可能时附带订单详情。
     */
    private void notifyOrderSuccess(IboxAccountEntity account, AnnouncementRes latest, MatchedMarketCollectionRes matched, String orderUuid) {
        try {
            if (!StringUtils.hasText(orderUuid)) {
                feishuMessageUtil.sendText("iBox批量下单成功，来源：公告监控，公告标题：" + latest.getTitle() + "，藏品名称：" + matched.getName());
                return;
            }

            long detailStartAt = System.nanoTime();
            IboxApiResponse<OrderDetailRes> detailResponse = iboxClient.get(account.getBearerToken(), String.format(UrlConstant.ORDER_DETAIL_URL, orderUuid), null, OrderDetailRes.class);
            log.info("【公告监控耗时】订单详情返回, uuid:{}, accountId:{}, orderId:{}, detailCostMs:{}, hasData:{}",
                    latest.getUuid(), account.getId(), orderUuid, elapsedMs(detailStartAt),
                    detailResponse != null && detailResponse.getData() != null);
            if (detailResponse == null || detailResponse.getCode() == null || detailResponse.getCode() != 0 || detailResponse.getData() == null) {
                feishuMessageUtil.sendText("iBox批量下单成功，来源：公告监控，公告标题：" + latest.getTitle() + "，藏品名称：" + matched.getName() + "，订单ID：" + orderUuid);
                return;
            }

            feishuMessageUtil.sendCard(buildOrderSuccessCard(latest, matched, detailResponse.getData()));
        } catch (Exception e) {
            log.warn("【飞书通知】发送下单成功通知失败", e);
        }
    }

    /**
     * 发送推荐位监控下单成功通知。
     */
    private void notifyRecommendAreaPurchaseSuccess(IboxAccountEntity account, HomeActivityAreaItemRes item, MarketCollectionEntity entity, String orderUuid) {
        String collectionName = entity == null || entity.getName() == null || entity.getName().isBlank() ? String.valueOf(item.getId()) : entity.getName();
        try {
            if (!StringUtils.hasText(orderUuid)) {
                feishuMessageUtil.sendText("iBox批量下单成功，来源：推荐位监控，推荐位ID：" + item.getId() + "，藏品名称：" + collectionName);
                return;
            }
            IboxApiResponse<OrderDetailRes> detailResponse = iboxClient.get(account.getBearerToken(), String.format(UrlConstant.ORDER_DETAIL_URL, orderUuid), null, OrderDetailRes.class);
            if (detailResponse == null || detailResponse.getCode() == null || detailResponse.getCode() != 0 || detailResponse.getData() == null) {
                feishuMessageUtil.sendText("iBox批量下单成功，来源：推荐位监控，推荐位ID：" + item.getId() + "，藏品名称：" + collectionName + "，订单ID：" + orderUuid);
                return;
            }
            OrderDetailRes detail = detailResponse.getData();
            feishuMessageUtil.sendText("iBox批量下单成功，来源：推荐位监控，推荐位ID：" + item.getId() + "，藏品名称：" + safeText(collectionName) + "，订单数量：" + (detail.getQuantity() == null ? "-" : detail.getQuantity()) + "，订单总价：" + formatPrice(detail.getPrice()) + "，订单ID：" + safeText(detail.getOrderUuid()));
        } catch (Exception e) {
            log.warn("【飞书通知】发送推荐位下单成功通知失败", e);
        }
    }

    /**
     * 构建下单成功的飞书卡片。
     */
    private Map<String, Object> buildOrderSuccessCard(AnnouncementRes latest, MatchedMarketCollectionRes matched, OrderDetailRes detail) {
        String collectionName = matched.getName();
        if (detail.getProductPreview() != null && StringUtils.hasText(detail.getProductPreview().getName())) {
            collectionName = detail.getProductPreview().getName();
        }

        StringBuilder content = new StringBuilder();
        content.append("**来源：** 公告监控").append("\n**公告标题：** ").append(safeText(latest.getTitle())).append("\n**藏品名称：** ").append(safeText(collectionName)).append("\n**订单数量：** ").append(detail.getQuantity() == null ? "-" : detail.getQuantity()).append("\n**订单总价：** ").append(formatPrice(detail.getPrice())).append("\n**下单时间：** ").append(safeText(detail.getCreatedAt())).append("\n**订单ID：** ").append(safeText(detail.getOrderUuid()));

        if (detail.getProducts() != null && !detail.getProducts().isEmpty()) {
            for (OrderDetailRes.ProductItem product : detail.getProducts()) {
                content.append("\n价格：").append(formatPrice(product.getPrice()));
            }
        }

        Map<String, Object> header = new HashMap<>();
        header.put("title", Map.of("tag", "plain_text", "content", "iBox 下单成功"));
        header.put("template", "green");

        Map<String, Object> element = new HashMap<>();
        element.put("tag", "markdown");
        element.put("content", content.toString());

        Map<String, Object> card = new HashMap<>();
        card.put("config", Map.of("wide_screen_mode", true, "enable_forward", true));
        card.put("header", header);
        card.put("elements", List.of(element));
        return card;
    }

    /**
     * 格式化价格并去掉末尾无意义的零。
     */
    private String formatPrice(BigDecimal price) {
        return price == null ? "-" : price.stripTrailingZeros().toPlainString();
    }

    /**
     * 为文本提供可打印的兜底值。
     */
    private String safeText(Object text) {
        if (text == null) {
            return "-";
        }
        String value = String.valueOf(text);
        return value.isBlank() ? "-" : value;
    }

    /**
     * 静默休眠，避免推荐位监控线程因中断异常刷日志。
     */
    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(Math.max(millis, 0L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 按需加载市场藏品缓存。
     */
    private void ensureMarketCacheLoaded() {
        if (!marketCollectionCache.isEmpty()) {
            return;
        }
        List<MarketCollectionEntity> list = marketCollectionService.listMarketCollection();
        marketCollectionCache.refresh(list);
    }

}
