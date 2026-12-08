package com.ibox.task;

import com.fasterxml.jackson.core.type.TypeReference;
import com.ibox.client.IboxClient;
import com.ibox.constants.UrlConstant;
import com.ibox.entity.IboxAccountEntity;
import com.ibox.model.ProxyInfo;
import com.ibox.model.req.ibox.BatchPurchaseConsignmentOrdersReq;
import com.ibox.model.res.ibox.IboxApiResponse;
import com.ibox.model.res.ibox.MarketCollectionListRes;
import com.ibox.model.res.ibox.MarketCollectionRes;
import com.ibox.service.IboxAccountService;
import com.ibox.service.IboxProxyService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 临时监听分类 86 的新商品，并用全部可用账号并发批量购买。 */
@Slf4j
@Component
public class Category86NewProductPurchaseTask {

    private static final int SEGMENT_ID = 86;
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 1000;
    private static final int MAX_COUNT = 9;
    private static final int MAX_SINGLE_PRICE = 10_000;
    private static final long ERROR_LOG_INTERVAL_MILLIS = 5_000L;

    private final IboxClient iboxClient;
    private final IboxAccountService iboxAccountService;
    private final IboxProxyService iboxProxyService;
    private final ExecutorService monitorExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService purchaseExecutor = Executors.newFixedThreadPool(16);
    private final Set<Long> seenProductIds = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean polling = new AtomicBoolean(false);
    private final AtomicLong lastErrorLogAt = new AtomicLong(0L);

    @Value("${ibox.category-86-purchase.enabled:true}")
    private boolean enabled;

    private volatile boolean baselineInitialized;

    public Category86NewProductPurchaseTask(IboxClient iboxClient, IboxAccountService iboxAccountService,
                                            IboxProxyService iboxProxyService) {
        this.iboxClient = iboxClient;
        this.iboxAccountService = iboxAccountService;
        this.iboxProxyService = iboxProxyService;
    }

    /** 每秒触发一次；上一轮未完成时跳过本次触发，避免重复扫描。 */
    @Scheduled(fixedRate = 10000, initialDelay = 1_0000L)
    public void scheduleMonitor() {
        if (!enabled || !polling.compareAndSet(false, true)) {
            return;
        }
        try {
            monitorExecutor.execute(() -> {
                try {
                    scanOnce();
                } finally {
                    polling.set(false);
                }
            });
        } catch (RuntimeException e) {
            polling.set(false);
            logFetchFailure("提交扫描任务失败", e);
        }
    }

    private void scanOnce() {
        List<MarketCollectionRes> products = fetchAllProducts();
        if (products == null) {
            return;
        }

        if (!baselineInitialized) {
            for (MarketCollectionRes product : products) {
                seenProductIds.add(product.getId());
            }
            baselineInitialized = true;
            log.info("【分类86新品监听】首次扫描建立基线，商品数量:{}", seenProductIds.size());
            return;
        }

        List<MarketCollectionRes> newProducts = new ArrayList<>();
        for (MarketCollectionRes product : products) {
            if (!seenProductIds.contains(product.getId())) {
                newProducts.add(product);
            }
        }
        if (newProducts.isEmpty()) {
            return;
        }

        try {
            List<IboxAccountEntity> accounts = iboxAccountService.list();
            if (accounts == null || accounts.isEmpty()) {
                logFetchFailure("发现新品，但没有可用账号；下轮继续尝试", null);
                return;
            }
            accounts = accounts.stream()
                    .filter(account -> account != null && StringUtils.hasText(account.getBearerToken()))
                    .toList();
            if (accounts.isEmpty()) {
                logFetchFailure("发现新品，但没有有效 Token 的账号；下轮继续尝试", null);
                return;
            }

            for (MarketCollectionRes product : newProducts) {
                if (!seenProductIds.add(product.getId())) {
                    continue;
                }
                log.info("【分类86新品监听】发现新增商品，开始多账号下单，productId:{}, name:{}, accountCount:{}, maxCount:{}, maxSinglePrice:{}",
                        product.getId(), product.getName(), accounts.size(), MAX_COUNT, MAX_SINGLE_PRICE);
                for (IboxAccountEntity account : accounts) {
                    purchaseExecutor.execute(() -> tryBatchPurchase(account, product));
                }
            }
        } catch (Exception e) {
            logFetchFailure("查询账号或提交购买任务失败", e);
        }
    }

    /** 任一页失败都不更新首次基线；每轮选一个代理供全部分页使用。 */
    private List<MarketCollectionRes> fetchAllProducts() {
        try {
            ProxyInfo proxyInfo = iboxProxyService.getNextConfigProxy();
            Map<Long, MarketCollectionRes> products = new LinkedHashMap<>();
            for (int pageNo = 1; pageNo <= MAX_PAGES; pageNo++) {
                String url = String.format(UrlConstant.MARKET_COLLECTION_LIST_URL, pageNo, PAGE_SIZE, SEGMENT_ID);
                IboxApiResponse<MarketCollectionListRes> response = iboxClient.get("", url, null,
                        new TypeReference<MarketCollectionListRes>() {}, proxyInfo);
                if (response == null || !Integer.valueOf(0).equals(response.getCode())
                        || response.getData() == null || response.getData().getList() == null) {
                    logFetchFailure("商品列表响应无效，pageNo:" + pageNo, null);
                    return null;
                }
                List<MarketCollectionRes> page = response.getData().getList();
                if (page.isEmpty() && Boolean.TRUE.equals(response.getData().getHasMore())) {
                    logFetchFailure("商品列表空页仍标记有下一页，pageNo:" + pageNo, null);
                    return null;
                }
                for (MarketCollectionRes product : page) {
                    if (product != null && product.getId() != null
                            && !"collection".equalsIgnoreCase(product.getItemType())) {
                        products.put(product.getId(), product);
                    }
                }
                if (!Boolean.TRUE.equals(response.getData().getHasMore())) {
                    return new ArrayList<>(products.values());
                }
            }
            logFetchFailure("商品列表超过最大分页数，未使用不完整结果", null);
            return null;
        } catch (Exception e) {
            logFetchFailure("拉取商品列表失败", e);
            return null;
        }
    }

    private void tryBatchPurchase(IboxAccountEntity account, MarketCollectionRes product) {
        try {
            BatchPurchaseConsignmentOrdersReq request = new BatchPurchaseConsignmentOrdersReq();
            request.setDigitalCollectionGroupId(product.getId());
            request.setMaxCount(MAX_COUNT);
            request.setMaxSinglePrice(MAX_SINGLE_PRICE);
            request.setPaymentPlatformCode(account.getDefaultPaymentPlatformCode() == null
                    ? 30 : account.getDefaultPaymentPlatformCode());
            request.setLevel(-1);

            IboxApiResponse<Map<String, Object>> response = iboxClient.post(account.getBearerToken(),
                    UrlConstant.BATCH_PURCHASE_CONSIGNMENT_ORDER_URL, request, new TypeReference<>() {});
            log.info("【分类86新品监听】批量下单完成，productId:{}, accountId:{}, response:{}",
                    product.getId(), account.getId(), response);
        } catch (Exception e) {
            log.error("【分类86新品监听】批量下单异常，productId:{}, accountId:{}",
                    product.getId(), account.getId(), e);
        }
    }

    private void logFetchFailure(String message, Throwable cause) {
        long now = System.currentTimeMillis();
        long previous = lastErrorLogAt.get();
        if (now - previous < ERROR_LOG_INTERVAL_MILLIS || !lastErrorLogAt.compareAndSet(previous, now)) {
            return;
        }
        if (cause == null) {
            log.warn("【分类86新品监听】{}", message);
        } else {
            log.warn("【分类86新品监听】{}", message, cause);
        }
    }

    @PreDestroy
    public void shutdown() {
        monitorExecutor.shutdownNow();
        purchaseExecutor.shutdownNow();
    }
}
