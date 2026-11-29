package com.ibox.manager.impl;

import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ibox.client.IboxClient;
import com.ibox.common.IboxAccountCache;
import com.ibox.common.SyntheticCenterCache;
import com.ibox.common.SyntheticTaskRuntimeManager;
import com.ibox.constants.UrlConstant;
import com.ibox.entity.IboxAccountEntity;
import com.ibox.entity.SyntheticTaskEntity;
import com.ibox.entity.SyntheticTaskRecordEntity;
import com.ibox.manager.SyntheticTaskManager;
import com.ibox.model.req.ibox.SyntheticConfirmReq;
import com.ibox.model.req.ibox.SyntheticSubmitReq;
import com.ibox.model.req.web.SyntheticTaskPageReq;
import com.ibox.model.req.web.SyntheticTaskRecordPageReq;
import com.ibox.model.req.web.SyntheticTaskSaveReq;
import com.ibox.model.req.web.SyntheticTaskUpdateReq;
import com.ibox.model.res.ibox.IboxApiResponse;
import com.ibox.model.res.ibox.SyntheticAlbumRes;
import com.ibox.model.res.ibox.SyntheticBurnAlbumGroupRes;
import com.ibox.model.res.ibox.SyntheticCenterRes;
import com.ibox.model.res.ibox.SyntheticConfirmRes;
import com.ibox.model.res.ibox.SyntheticSubmitRes;
import com.ibox.model.res.ibox.SyntheticTaskStatusRes;
import com.ibox.model.res.web.MonitorTaskExecuteRes;
import com.ibox.model.res.web.PageResponse;
import com.ibox.model.res.web.SyntheticTaskRecordRes;
import com.ibox.model.res.web.SyntheticTaskRes;
import com.ibox.service.IboxAccountService;
import com.ibox.service.SyntheticTaskRecordService;
import com.ibox.service.SyntheticTaskService;
import com.ibox.utils.FeishuMessageUtil;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import org.springframework.web.util.UriUtils;

/**
 * 活动合成任务管理器实现。
 *
 * <p>当前版本采用“单任务单账号”的执行模型：</p>
 * <p>1. 前端只能选择一个账号。</p>
 * <p>2. 预热阶段查询 center detail 使用任务账号 token。</p>
 * <p>3. submit、task 查询和 confirm 使用同一个任务账号 token。</p>
 * <p>4. prepared context 显式绑定 accountId，避免串号。</p>
 *
 * <p>服务端任务 ID 保存在执行记录中，重启后可继续查询未完成任务。</p>
 */
@Slf4j
@Service
public class SyntheticTaskManagerImpl implements SyntheticTaskManager {

    private static final String MATERIAL_STRATEGY_MANUAL = "MANUAL";
    private static final String MATERIAL_STRATEGY_AUTO_MATCH = "AUTO_MATCH";
    private static final long PREPARE_AHEAD_MILLIS = 30_000L;
    private static final long TASK_POLL_INTERVAL_MILLIS = 250L;
    private static final long TASK_POLL_TIMEOUT_MILLIS = 120_000L;
    private static final int MAX_CONSECUTIVE_SUBMIT_FAILURES = 3;
    private static final int MATERIAL_INSUFFICIENT_CODE = 500009;

    private final ConcurrentHashMap<Long, PreparedExecutionContext> preparedContextMap = new ConcurrentHashMap<>();

    @Autowired
    private SyntheticTaskService syntheticTaskService;

    @Autowired
    private SyntheticTaskRecordService syntheticTaskRecordService;

    @Autowired
    private IboxAccountService iboxAccountService;

    @Autowired
    private IboxAccountCache iboxAccountCache;

    @Autowired
    private IboxClient iboxClient;

    @Autowired
    private SyntheticTaskRuntimeManager syntheticTaskRuntimeManager;

    @Autowired
    private FeishuMessageUtil feishuMessageUtil;

    @Autowired
    private SyntheticCenterCache syntheticCenterCache;

    @Override
    public PageResponse<SyntheticTaskRes> list(SyntheticTaskPageReq req) {
        LambdaQueryWrapper<SyntheticTaskEntity> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.like(StringUtils.hasText(req.getTaskName()), SyntheticTaskEntity::getTaskName, req.getTaskName());
        queryWrapper.eq(req.getStatus() != null, SyntheticTaskEntity::getStatus, req.getStatus());
        queryWrapper.eq(req.getRunning() != null, SyntheticTaskEntity::getRunning, req.getRunning());
        queryWrapper.eq(req.getActivityId() != null, SyntheticTaskEntity::getActivityId, req.getActivityId());
        queryWrapper.apply(req.getAccountId() != null, "FIND_IN_SET({0}, account_ids)", req.getAccountId());
        queryWrapper.orderByDesc(SyntheticTaskEntity::getId);
        IPage<SyntheticTaskEntity> page = syntheticTaskService.page(new Page<>(req.getPageNum(), req.getPageSize()), queryWrapper);
        return PageResponse.of(page.getCurrent(), page.getSize(), page.getTotal(), page.getRecords().stream().map(this::buildTaskRes).toList());
    }

    @Override
    public SyntheticTaskRes getById(Long id) {
        SyntheticTaskEntity entity = syntheticTaskService.getById(id);
        return entity == null ? null : buildTaskRes(entity);
    }

    @Override
    public PageResponse<SyntheticTaskRecordRes> recordList(SyntheticTaskRecordPageReq req) {
        LambdaQueryWrapper<SyntheticTaskRecordEntity> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(req.getTaskId() != null, SyntheticTaskRecordEntity::getTaskId, req.getTaskId());
        queryWrapper.eq(req.getAccountId() != null, SyntheticTaskRecordEntity::getAccountId, req.getAccountId());
        queryWrapper.eq(req.getSuccessFlag() != null, SyntheticTaskRecordEntity::getSuccessFlag, req.getSuccessFlag());
        queryWrapper.orderByDesc(SyntheticTaskRecordEntity::getId);
        IPage<SyntheticTaskRecordEntity> page = syntheticTaskRecordService.page(new Page<>(req.getPageNum(), req.getPageSize()), queryWrapper);
        return PageResponse.of(page.getCurrent(), page.getSize(), page.getTotal(), page.getRecords().stream().map(this::buildRecordRes).toList());
    }

    @Override
    public boolean save(SyntheticTaskSaveReq req) {
        applyDefaults(req);
        validateTask(req.getTaskName(), req.getActivityId(), req.getSyntheticId(), req.getAccountIds(), req.getExecuteStartTime(), req.getExecuteEndTime(), req.getMaxSyntheticCount(), req.getIntervalMillis());

        SyntheticTaskEntity entity = new SyntheticTaskEntity();
        BeanUtils.copyProperties(req, entity);
        entity.setAccountIds(joinLongValues(req.getAccountIds()));
        entity.setMaterialAlbumIds(joinLongValues(req.getMaterialAlbumIds()));
        entity.setMaterialStrategy(normalizeMaterialStrategy(req.getMaterialStrategy()));
        entity.setSuccessCount(0);
        entity.setRunning(0);
        entity.setLastResultCode(null);
        entity.setLastResultMessage(null);
        boolean saved = syntheticTaskService.save(entity);
        if (saved && entity.getId() != null) {
            prepareContextAfterMutation(entity.getId());
        }
        return saved;
    }

    @Override
    public boolean updateById(SyntheticTaskUpdateReq req) {
        applyDefaults(req);
        validateTask(req.getTaskName(), req.getActivityId(), req.getSyntheticId(), req.getAccountIds(), req.getExecuteStartTime(), req.getExecuteEndTime(), req.getMaxSyntheticCount(), req.getIntervalMillis());

        SyntheticTaskEntity origin = syntheticTaskService.getById(req.getId());
        if (origin == null) {
            throw new IllegalArgumentException("任务不存在");
        }

        preparedContextMap.remove(req.getId());

        SyntheticTaskEntity entity = new SyntheticTaskEntity();
        entity.setId(req.getId());
        entity.setTaskName(req.getTaskName());
        entity.setActivityId(req.getActivityId());
        entity.setActivityName(req.getActivityName());
        entity.setSyntheticId(req.getSyntheticId());
        entity.setChannelName(req.getChannelName());
        entity.setAccountIds(joinLongValues(req.getAccountIds()));
        entity.setTargetGroupId(req.getTargetGroupId());
        entity.setTargetGroupName(req.getTargetGroupName());
        entity.setMaterialStrategy(normalizeMaterialStrategy(req.getMaterialStrategy()));
        entity.setMaterialAlbumIds(joinLongValues(req.getMaterialAlbumIds()));
        entity.setMaxSyntheticCount(req.getMaxSyntheticCount());
        entity.setExecuteStartTime(req.getExecuteStartTime());
        entity.setExecuteEndTime(req.getExecuteEndTime());
        entity.setIntervalMillis(req.getIntervalMillis());
        entity.setStatus(req.getStatus());
        entity.setRemark(req.getRemark());
        boolean updated = syntheticTaskService.updateById(entity);
        if (updated) {
            prepareContextAfterMutation(entity.getId());
        }
        return updated;
    }

    @Override
    public boolean removeById(Long id) {
        syntheticTaskRuntimeManager.stop(id);
        preparedContextMap.remove(id);

        SyntheticTaskEntity update = new SyntheticTaskEntity();
        update.setId(id);
        update.setRunning(0);
        syntheticTaskService.updateById(update);
        return syntheticTaskService.removeById(id);
    }

    @Override
    public MonitorTaskExecuteRes startById(Long id) {
        MonitorTaskExecuteRes res = new MonitorTaskExecuteRes();
        res.setTaskId(id);
        res.setStartTime(LocalDateTime.now());

        SyntheticTaskEntity task = syntheticTaskService.getById(id);
        if (task == null) {
            fillExecuteRes(res, false, false, "任务不存在");
            return res;
        }
        if (task.getStatus() == null || task.getStatus() != 1) {
            fillExecuteRes(res, false, false, "任务未启用");
            return res;
        }
        if (extractSingleAccountId(task) == null) {
            fillExecuteRes(res, false, false, "任务未配置可用账号");
            return res;
        }
        if (isTargetReached(task)) {
            fillExecuteRes(res, false, false, "任务已达到成功上限");
            return res;
        }
        if (isUnresolved(getLatestRecord(id))) {
            fillExecuteRes(res, false, false, "上次提交或确认结果待核实，请先处理执行记录");
            return res;
        }

        boolean started = syntheticTaskRuntimeManager.start(id, () -> executeTaskLoop(id));
        if (started) {
            SyntheticTaskEntity update = new SyntheticTaskEntity();
            update.setId(id);
            update.setRunning(1);
            syntheticTaskService.updateById(update);
            fillExecuteRes(res, true, true, "任务已启动");
        } else {
            fillExecuteRes(res, false, true, "任务已在运行中");
        }
        return res;
    }

    @Override
    public MonitorTaskExecuteRes stopById(Long id) {
        MonitorTaskExecuteRes res = new MonitorTaskExecuteRes();
        res.setTaskId(id);
        res.setStartTime(LocalDateTime.now());

        boolean stopped = syntheticTaskRuntimeManager.stop(id);
        preparedContextMap.remove(id);

        SyntheticTaskEntity update = new SyntheticTaskEntity();
        update.setId(id);
        update.setRunning(0);
        syntheticTaskService.updateById(update);

        fillExecuteRes(res, stopped, false, stopped ? "任务已停止" : "任务未在运行");
        return res;
    }

    private void executeTaskLoop(Long taskId) {
        if (shouldStop(taskId)) {
            return;
        }

        SyntheticTaskEntity task = syntheticTaskService.getById(taskId);
        if (task == null) {
            stopTask(taskId, "任务不存在，已自动停止");
            return;
        }
        if (task.getStatus() == null || task.getStatus() != 1) {
            stopTask(taskId, "任务已禁用，自动停止");
            return;
        }
        if (isTargetReached(task)) {
            stopTask(taskId, "已达到最大成功次数，自动停止");
            return;
        }
        SyntheticTaskRecordEntity latestRecord = getLatestRecord(taskId);
        if (isUnresolved(latestRecord)) {
            stopTask(taskId, "上次提交或确认结果待核实，请先处理执行记录");
            return;
        }
        if (isPending(latestRecord)) {
            advancePending(task, latestRecord);
            sleep(isPending(getLatestRecord(taskId)) ? TASK_POLL_INTERVAL_MILLIS : normalizeInterval(task.getIntervalMillis()));
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        if (task.getExecuteStartTime() == null) {
            updateLastResult(taskId, "NO_START_TIME", "未配置开始时间");
            sleep(1000L);
            return;
        }

        long millisUntilExecute = Duration.between(now, task.getExecuteStartTime()).toMillis();
        if (millisUntilExecute > PREPARE_AHEAD_MILLIS) {
            sleep(Math.min(millisUntilExecute - PREPARE_AHEAD_MILLIS, 1000L));
            return;
        }

        prepareExecutionContextIfNeeded(task);

        if (LocalDateTime.now().isBefore(task.getExecuteStartTime())) {
            long remainMillis = Duration.between(LocalDateTime.now(), task.getExecuteStartTime()).toMillis();
            sleep(Math.min(Math.max(remainMillis, 5L), 50L));
            return;
        }

        firePreparedOrFallback(task);
        sleep(isPending(getLatestRecord(taskId)) ? TASK_POLL_INTERVAL_MILLIS : normalizeInterval(task.getIntervalMillis()));
    }

    private void prepareExecutionContextIfNeeded(SyntheticTaskEntity task) {
        PreparedExecutionContext context = preparedContextMap.get(task.getId());
        if (context != null) {
            return;
        }
        PreparedExecutionContext prepared = prepareExecutionContext(task);
        if (prepared != null) {
            preparedContextMap.put(task.getId(), prepared);
        }
    }

    private PreparedExecutionContext prepareExecutionContext(SyntheticTaskEntity task) {
        IboxAccountEntity account = getTaskAccount(task);
        if (account == null || !StringUtils.hasText(account.getBearerToken())) {
            updateLastResult(task.getId(), "ACCOUNT_INVALID", "未找到可用账号或账号 token 为空");
            return null;
        }

        // 预热阶段优先复用历史成功的 center detail 缓存。
        // 只要创建任务、查看详情、或此前执行过程中任一阶段成功拿到过一次 center detail，
        // 这里就尽量不再重复回源接口。
        SyntheticCenterRes center = fetchAndCacheCenterDetail(account, task.getSyntheticId(), "预热阶段", task.getId());
        if (center == null) {
            updateLastResult(task.getId(), "PREPARE_CENTER_FAIL", "预热阶段获取合成中心详情失败");
            return null;
        }
        if (center.getEndTime() != null && LocalDateTime.now().isAfter(ofMillis(center.getEndTime()))) {
            updateLastResult(task.getId(), "PREPARE_CENTER_ENDED", "预热阶段发现活动已结束");
            return null;
        }

        List<Long> materialIds = resolveMaterialAlbumIds(task, center);
        if (CollectionUtils.isEmpty(materialIds)) {
            updateLastResult(task.getId(), "PREPARE_MATERIAL_EMPTY", "预热阶段未匹配到可用材料");
            return null;
        }

        SyntheticSubmitReq submitReq = new SyntheticSubmitReq();
        submitReq.setSyntheticId(task.getSyntheticId());
        submitReq.setSyntheticNum(1);
        submitReq.setPreferentialAlbumIds(materialIds);

        updateLastResult(task.getId(), "PREPARED", "预热完成，等待执行");
        return new PreparedExecutionContext(task.getId(), account.getId(), account, center, materialIds, submitReq, System.currentTimeMillis());
    }

    private void firePreparedOrFallback(SyntheticTaskEntity task) {
        PreparedExecutionContext context = preparedContextMap.get(task.getId());
        Long currentAccountId = extractSingleAccountId(task);
        if (context != null && Objects.equals(currentAccountId, context.getAccountId())
            && context.getAccount() != null && StringUtils.hasText(context.getAccount().getBearerToken())) {
            submitOnce(task, context.getAccount(), context.getSubmitReq());
            return;
        }
        executeOnceFallback(task);
    }

    private void executeOnceFallback(SyntheticTaskEntity task) {
        IboxAccountEntity account = getTaskAccount(task);
        if (account == null || !StringUtils.hasText(account.getBearerToken())) {
            updateLastResult(task.getId(), "ACCOUNT_INVALID", "未找到可用账号或账号 token 为空");
            return;
        }
        SyntheticCenterRes center = fetchAndCacheCenterDetail(account, task.getSyntheticId(), "实时兜底", task.getId());
        if (center == null) {
            saveRecord(task, account, null, null, "CENTER_FAIL", "获取合成中心详情失败", false, null);
            updateLastResult(task.getId(), "CENTER_FAIL", "获取合成中心详情失败");
            return;
        }
        if (center.getEndTime() != null && LocalDateTime.now().isAfter(ofMillis(center.getEndTime()))) {
            saveRecord(task, account, null, center, "CENTER_ENDED", "活动已结束", false, null);
            stopTask(task.getId(), "活动已结束，自动停止");
            return;
        }
        List<Long> materialIds = resolveMaterialAlbumIds(task, center);
        if (CollectionUtils.isEmpty(materialIds)) {
            saveRecord(task, account, null, center, "MATERIAL_EMPTY", "未匹配到可用材料", false, null);
            updateLastResult(task.getId(), "MATERIAL_EMPTY", "未匹配到可用材料");
            syntheticCenterCache.remove(account.getId(), task.getSyntheticId());
            stopTask(task.getId(), "未匹配到可用材料，已停止自动重试");
            return;
        }
        SyntheticSubmitReq req = new SyntheticSubmitReq();
        req.setSyntheticId(task.getSyntheticId());
        req.setSyntheticNum(1);
        req.setPreferentialAlbumIds(materialIds);
        submitOnce(task, account, req);
    }

    private void submitOnce(SyntheticTaskEntity task, IboxAccountEntity account, SyntheticSubmitReq req) {
        // 先落库。若进程在 POST 期间退出，重启后不会无条件重发。
        SyntheticTaskRecordEntity record = new SyntheticTaskRecordEntity();
        record.setTaskId(task.getId());
        record.setAccountId(account.getId());
        record.setActivityId(task.getActivityId());
        record.setSyntheticId(task.getSyntheticId());
        record.setRequestPayload(JSONObject.toJSONString(req));
        record.setResultCode("SUBMITTING");
        record.setResultMessage("正在提交合成");
        record.setSuccessFlag(0);
        syntheticTaskRecordService.save(record);

        IboxApiResponse<SyntheticSubmitRes> response;
        try {
            response = iboxClient.post(account.getBearerToken(), UrlConstant.SYNTHETIC_SUBMIT_URL, req, SyntheticSubmitRes.class);
        } catch (RuntimeException ex) {
            log.warn("【活动合成任务】submit 请求结果不明, taskId:{}, accountId:{}", task.getId(), account.getId(), ex);
            markUnresolved(task, record, "SUBMIT_UNCERTAIN", "submit 请求结果不明，需人工核实", "submit", null);
            return;
        }
        if (response == null) {
            markUnresolved(task, record, "SUBMIT_UNCERTAIN", "submit 未返回有效响应，需人工核实", "submit", null);
            return;
        }
        if (!isSuccess(response)) {
            String message = defaultMessage(response.getMessage(), "提交合成失败");
            markRecord(record, "SUBMIT_FAIL", message, "submit", response, false);
            updateLastResult(task.getId(), "SUBMIT_FAIL", message);
            if (Integer.valueOf(MATERIAL_INSUFFICIENT_CODE).equals(response.getCode()) || message.contains("材料不足")) {
                syntheticCenterCache.remove(account.getId(), task.getSyntheticId());
                stopTask(task.getId(), "合成材料不足，已停止自动重试：" + message);
            } else if (hasReachedSubmitFailureLimit(task.getId())) {
                syntheticCenterCache.remove(account.getId(), task.getSyntheticId());
                stopTask(task.getId(), "连续提交失败 " + MAX_CONSECUTIVE_SUBMIT_FAILURES + " 次，已停止自动重试；最近原因：" + message);
            }
            return;
        }
        SyntheticSubmitRes data = response.getData();
        if (data == null || !StringUtils.hasText(data.getTaskId())) {
            markUnresolved(task, record, "SUBMIT_UNCERTAIN", "submit 成功但缺少 taskId，需人工核实", "submit", response);
            return;
        }
        record.setServerTaskId(data.getTaskId());
        markRecord(record, "SUBMITTED", "已提交，服务端状态: " + defaultMessage(data.getStatus(), "-"), "submit", response, false);
        updateLastResult(task.getId(), "SUBMITTED", "合成已提交，等待任务完成");
    }

    private void advancePending(SyntheticTaskEntity task, SyntheticTaskRecordEntity record) {
        IboxAccountEntity account = getAccount(record.getAccountId());
        if (account == null || !StringUtils.hasText(account.getBearerToken()) || !StringUtils.hasText(record.getServerTaskId())) {
            markUnresolved(task, record, "TASK_UNCERTAIN", "服务端任务缺少有效账号、token 或 taskId", null, null);
            return;
        }
        if ("TASK_OK".equals(record.getResultCode())) {
            confirmPending(task, record, account);
            return;
        }
        if (record.getCreatedAt() != null
            && Duration.between(record.getCreatedAt(), LocalDateTime.now()).toMillis() > TASK_POLL_TIMEOUT_MILLIS) {
            markUnresolved(task, record, "TASK_TIMEOUT", "查询服务端任务超时，需人工核实", null, null);
            return;
        }
        IboxApiResponse<SyntheticTaskStatusRes> response;
        try {
            String taskIdPath = UriUtils.encodePathSegment(record.getServerTaskId(), StandardCharsets.UTF_8);
            response = iboxClient.get(account.getBearerToken(), String.format(UrlConstant.SYNTHETIC_QUERY_URL, taskIdPath), null, SyntheticTaskStatusRes.class);
        } catch (RuntimeException ex) {
            log.warn("【活动合成任务】查询任务异常, taskId:{}, serverTaskId:{}", task.getId(), record.getServerTaskId(), ex);
            markRecord(record, "TASK_WAIT", "查询服务端任务异常，继续轮询", null, null, false);
            return;
        }
        if (response == null) {
            markRecord(record, "TASK_WAIT", "查询服务端任务无响应，继续轮询", null, null, false);
            return;
        }
        if (!isSuccess(response)) {
            String message = defaultMessage(response.getMessage(), "服务端任务查询失败");
            markUnresolved(task, record, "TASK_UNCERTAIN", message + "，需人工核实", "task", response);
            return;
        }
        SyntheticTaskStatusRes data = response.getData();
        String status = data == null ? null : data.getStatus();
        if ("wait".equals(status)) {
            markRecord(record, "TASK_WAIT", "服务端任务等待中", "task", response, false);
            updateLastResult(task.getId(), "TASK_WAIT", "服务端任务等待中");
            return;
        }
        if ("ok".equals(status)) {
            markRecord(record, "TASK_OK", "服务端任务已完成，准备确认", "task", response, false);
            confirmPending(task, record, account);
            return;
        }
        String failCode = data == null || data.getFailCode() == null ? "" : data.getFailCode().toString();
        markUnresolved(task, record, "TASK_UNCERTAIN", "未知任务状态: " + defaultMessage(status, "-") + "，failCode: " + failCode, "task", response);
    }

    private void confirmPending(SyntheticTaskEntity task, SyntheticTaskRecordEntity record, IboxAccountEntity account) {
        if (account.getIboxUid() == null) {
            markUnresolved(task, record, "CONFIRM_UNCERTAIN", "账号缺少 iBox UID，无法确认", null, null);
            return;
        }
        SyntheticConfirmReq req = new SyntheticConfirmReq();
        req.setSyntheticId(record.getSyntheticId());
        req.setTaskId(record.getServerTaskId());
        markRecord(record, "CONFIRMING", "正在确认合成", null, null, false);
        IboxApiResponse<SyntheticConfirmRes> response;
        try {
            response = iboxClient.post(account.getBearerToken(), String.format(UrlConstant.SYNTHETIC_CONFIRM_URL, account.getIboxUid()), req, SyntheticConfirmRes.class);
        } catch (RuntimeException ex) {
            log.warn("【活动合成任务】confirm 请求结果不明, taskId:{}, serverTaskId:{}", task.getId(), record.getServerTaskId(), ex);
            markUnresolved(task, record, "CONFIRM_UNCERTAIN", "confirm 请求结果不明，需人工核实", "confirm", null);
            return;
        }
        if (!isSuccess(response)) {
            markUnresolved(task, record, "CONFIRM_UNCERTAIN", "confirm 未成功，需人工核实: " + (response == null ? "无响应" : defaultMessage(response.getMessage(), String.valueOf(response.getCode()))), "confirm", response);
            return;
        }
        SyntheticConfirmRes data = response.getData();
        int successCount = (task.getSuccessCount() == null ? 0 : task.getSuccessCount()) + 1;
        SyntheticTaskEntity update = new SyntheticTaskEntity();
        update.setId(task.getId());
        update.setSuccessCount(successCount);
        update.setLastExecuteTime(LocalDateTime.now());
        update.setLastResultCode("SUCCESS");
        update.setLastResultMessage("合成成功");
        syntheticTaskService.updateById(update);
        String details = data == null ? "" : String.format("，total:%s，syntheticNum:%s，aboutTargetNum:%s", data.getTotal(), data.getSyntheticNum(), data.getAboutTargetNum());
        markRecord(record, "SUCCESS", "合成成功" + details, "confirm", response, true);
        sendSuccessFeishuMessage(task, account, successCount, record.getServerTaskId());
        if (isTargetReached(task.getMaxSyntheticCount(), successCount)) {
            stopTask(task.getId(), "已达到最大成功次数，自动停止");
        }
    }

    private SyntheticTaskRecordEntity getLatestRecord(Long taskId) {
        return syntheticTaskRecordService.getOne(new LambdaQueryWrapper<SyntheticTaskRecordEntity>()
            .eq(SyntheticTaskRecordEntity::getTaskId, taskId)
            .orderByDesc(SyntheticTaskRecordEntity::getId).last("LIMIT 1"));
    }

    private boolean hasReachedSubmitFailureLimit(Long taskId) {
        List<SyntheticTaskRecordEntity> recent = syntheticTaskRecordService.list(
            new LambdaQueryWrapper<SyntheticTaskRecordEntity>()
                .eq(SyntheticTaskRecordEntity::getTaskId, taskId)
                .orderByDesc(SyntheticTaskRecordEntity::getId)
                .last("LIMIT " + MAX_CONSECUTIVE_SUBMIT_FAILURES));
        return recent != null && recent.size() == MAX_CONSECUTIVE_SUBMIT_FAILURES
            && recent.stream().allMatch(item -> "SUBMIT_FAIL".equals(item.getResultCode()));
    }

    private boolean isPending(SyntheticTaskRecordEntity record) {
        return record != null && ("SUBMITTED".equals(record.getResultCode())
            || "TASK_WAIT".equals(record.getResultCode()) || "TASK_OK".equals(record.getResultCode()));
    }

    private boolean isUnresolved(SyntheticTaskRecordEntity record) {
        return record != null && ("SUBMITTING".equals(record.getResultCode())
            || "SUBMIT_UNCERTAIN".equals(record.getResultCode()) || "TASK_TIMEOUT".equals(record.getResultCode())
            || "TASK_UNCERTAIN".equals(record.getResultCode()) || "CONFIRMING".equals(record.getResultCode())
            || "CONFIRM_UNCERTAIN".equals(record.getResultCode()));
    }

    private void markUnresolved(SyntheticTaskEntity task, SyntheticTaskRecordEntity record, String code,
                                String message, String stage, Object response) {
        markRecord(record, code, message, stage, response, false);
        updateLastResult(task.getId(), code, message);
        stopTask(task.getId(), message);
    }

    private void markRecord(SyntheticTaskRecordEntity record, String code, String message,
                            String stage, Object response, boolean success) {
        record.setResultCode(code);
        record.setResultMessage(message);
        record.setSuccessFlag(success ? 1 : 0);
        if (stage != null) {
            JSONObject responses = record.getResponsePayload() == null
                ? new JSONObject() : JSONObject.parseObject(record.getResponsePayload());
            responses.put(stage, response);
            record.setResponsePayload(responses.toJSONString());
        }
        syntheticTaskRecordService.updateById(record);
    }

    private List<Long> resolveMaterialAlbumIds(SyntheticTaskEntity task, SyntheticCenterRes center) {
        List<Long> manualIds = parseLongValues(task.getMaterialAlbumIds());
        if (CollectionUtils.isEmpty(center.getBurnAlbums())) {
            return Collections.emptyList();
        }

        boolean manual = MATERIAL_STRATEGY_MANUAL.equalsIgnoreCase(normalizeMaterialStrategy(task.getMaterialStrategy()));
        if (manual && CollectionUtils.isEmpty(manualIds)) {
            return Collections.emptyList();
        }
        List<Long> result = new ArrayList<>();
        for (SyntheticBurnAlbumGroupRes group : center.getBurnAlbums()) {
            if (group == null || group.getGroupId() == null || CollectionUtils.isEmpty(group.getAlbums())) {
                return Collections.emptyList();
            }
            boolean matched = false;
            for (SyntheticAlbumRes album : group.getAlbums()) {
                if (album != null && (!manual || manualIds.contains(album.getId()))) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return Collections.emptyList();
            }
            // 配置和界面仍以 album.id 选择材料；submit 接口要求的是材料分组 ID。
            result.add(group.getGroupId());
        }
        return result;
    }

    private void saveRecord(SyntheticTaskEntity task, IboxAccountEntity account, Object requestBody, Object responseBody, String resultCode, String resultMessage, boolean success, List<Long> tokenIds) {
        SyntheticTaskRecordEntity record = new SyntheticTaskRecordEntity();
        record.setTaskId(task.getId());
        record.setAccountId(account == null ? null : account.getId());
        record.setActivityId(task.getActivityId());
        record.setSyntheticId(task.getSyntheticId());
        record.setRequestPayload(requestBody == null ? null : JSONObject.toJSONString(requestBody));
        record.setResponsePayload(responseBody == null ? null : JSONObject.toJSONString(responseBody));
        record.setResultCode(resultCode);
        record.setResultMessage(resultMessage);
        record.setSuccessFlag(success ? 1 : 0);
        record.setTargetTokenIds(joinLongValues(tokenIds));
        syntheticTaskRecordService.save(record);
    }

    private void validateTask(String taskName, Long activityId, Long syntheticId, List<Long> accountIds, LocalDateTime executeStartTime, LocalDateTime executeEndTime, Integer maxSyntheticCount, Long intervalMillis) {
        if (!StringUtils.hasText(taskName)) {
            throw new IllegalArgumentException("任务名称不能为空");
        }
        if (activityId == null) {
            throw new IllegalArgumentException("活动 ID 不能为空");
        }
        if (syntheticId == null) {
            throw new IllegalArgumentException("合成通道 ID 不能为空");
        }
        if (CollectionUtils.isEmpty(accountIds)) {
            throw new IllegalArgumentException("至少选择一个账号");
        }
        if (accountIds.size() != 1) {
            throw new IllegalArgumentException("活动合成任务只允许选择一个账号");
        }
        if (executeStartTime == null) {
            throw new IllegalArgumentException("开始时间不能为空");
        }
        if (executeEndTime != null && !executeStartTime.isBefore(executeEndTime)) {
            throw new IllegalArgumentException("开始时间必须早于结束时间");
        }
        if (maxSyntheticCount == null || maxSyntheticCount < 1) {
            throw new IllegalArgumentException("最大成功次数必须大于 0");
        }
        if (intervalMillis == null || intervalMillis < 50L) {
            throw new IllegalArgumentException("执行间隔不能小于 50 毫秒");
        }
    }

    private void applyDefaults(SyntheticTaskSaveReq req) {
        if (!StringUtils.hasText(req.getTaskName())) {
            req.setTaskName(generateRandomTaskCode());
        }
        if (req.getMaxSyntheticCount() == null || req.getMaxSyntheticCount() <= 0) {
            req.setMaxSyntheticCount(5);
        }
    }

    private void applyDefaults(SyntheticTaskUpdateReq req) {
        if (!StringUtils.hasText(req.getTaskName())) {
            req.setTaskName(generateRandomTaskCode());
        }
        if (req.getMaxSyntheticCount() == null || req.getMaxSyntheticCount() <= 0) {
            req.setMaxSyntheticCount(5);
        }
    }

    private String generateRandomTaskCode() {
        StringBuilder builder = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            builder.append(ThreadLocalRandom.current().nextInt(10));
        }
        return builder.toString();
    }

    /**
     * 创建或编辑任务后立即尝试预热。
     *
     * <p>这样即使活动开始时 center/detail 接口挂掉，
     * 只要这里成功预热过一次，运行时仍然可以优先走缓存直接 confirm。</p>
     */
    private void prepareContextAfterMutation(Long taskId) {
        if (taskId == null) {
            return;
        }
        SyntheticTaskEntity latest = syntheticTaskService.getById(taskId);
        if (latest == null) {
            return;
        }
        PreparedExecutionContext prepared = prepareExecutionContext(latest);
        if (prepared != null) {
            preparedContextMap.put(taskId, prepared);
        }
    }

    /**
     * 统一获取并缓存 center detail。
     *
     * <p>活动合成任务的预热和实时兜底都通过这里读取 center detail，
     * 只要任意阶段成功拿到过一次数据，就放入统一缓存，后续优先复用。</p>
     *
     * @param account     当前任务账号
     * @param syntheticId 通道ID
     * @param stageLabel  调用阶段标识，仅用于日志定位
     * @param taskId      任务ID
     * @return center detail；未命中且接口失败时返回 null
     */
    private SyntheticCenterRes fetchAndCacheCenterDetail(IboxAccountEntity account, Long syntheticId, String stageLabel, Long taskId) {
        if (account == null || account.getId() == null || syntheticId == null) {
            return null;
        }

        // 缓存按账号ID + 通道ID隔离，避免不同账号的资格和材料状态相互串用。
        SyntheticCenterRes cached = syntheticCenterCache.get(account.getId(), syntheticId);
        if (cached != null) {
            log.info("【活动接口】命中 center detail 缓存, stage:{}, taskId:{}, syntheticId:{}, accountId:{}", stageLabel, taskId, syntheticId, account.getId());
            return cached;
        }

        // 只有缓存未命中时才回源调用。
        // 成功结果立即入缓存；失败结果不写缓存，也不覆盖已有好缓存。
        log.info("【活动接口】开始调用 center detail({}), taskId:{}, syntheticId:{}, accountId:{}", stageLabel, taskId, syntheticId, account.getId());
        IboxApiResponse<SyntheticCenterRes> centerResponse = iboxClient.get(account.getBearerToken(), String.format(UrlConstant.SYNTHETIC_CENTER_DETAIL_URL, syntheticId), null, SyntheticCenterRes.class);
        log.info("【活动接口】center detail({}) 调用结束, success:{}, taskId:{}, syntheticId:{}, accountId:{}", stageLabel, isSuccess(centerResponse), taskId, syntheticId, account.getId());
        if (!isSuccess(centerResponse) || centerResponse.getData() == null) {
            return null;
        }
        syntheticCenterCache.put(account.getId(), syntheticId, centerResponse.getData());
        return centerResponse.getData();
    }

    private void updateLastResult(Long taskId, String code, String message) {
        SyntheticTaskEntity update = new SyntheticTaskEntity();
        update.setId(taskId);
        update.setLastExecuteTime(LocalDateTime.now());
        update.setLastResultCode(code);
        update.setLastResultMessage(message);
        syntheticTaskService.updateById(update);
    }

    private void stopTask(Long taskId, String message) {
        SyntheticTaskEntity update = new SyntheticTaskEntity();
        update.setId(taskId);
        update.setRunning(0);
        update.setLastExecuteTime(LocalDateTime.now());
        update.setLastResultMessage(message);
        syntheticTaskService.updateById(update);
        preparedContextMap.remove(taskId);
        syntheticTaskRuntimeManager.stop(taskId);
    }

    private void fillExecuteRes(MonitorTaskExecuteRes res, boolean success, boolean running, String message) {
        res.setSuccess(success);
        res.setRunning(running);
        res.setMessage(message);
        res.setEndTime(LocalDateTime.now());
    }

    private boolean shouldStop(Long taskId) {
        return Thread.currentThread().isInterrupted() || !syntheticTaskRuntimeManager.isRunning(taskId);
    }

    private boolean isTargetReached(SyntheticTaskEntity task) {
        return isTargetReached(task.getMaxSyntheticCount(), task.getSuccessCount() == null ? 0 : task.getSuccessCount());
    }

    private boolean isTargetReached(Integer maxCount, int successCount) {
        return maxCount != null && maxCount > 0 && successCount >= maxCount;
    }

    private long normalizeInterval(Long intervalMillis) {
        return intervalMillis == null || intervalMillis <= 0 ? 1000L : intervalMillis;
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(Math.max(millis, 0L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private IboxAccountEntity getTaskAccount(SyntheticTaskEntity task) {
        Long accountId = extractSingleAccountId(task);
        return accountId == null ? null : getAccount(accountId);
    }

    private Long extractSingleAccountId(SyntheticTaskEntity task) {
        List<Long> accountIds = parseLongValues(task.getAccountIds());
        if (CollectionUtils.isEmpty(accountIds)) {
            return null;
        }
        return accountIds.getFirst();
    }

    private IboxAccountEntity getAccount(Long accountId) {
        IboxAccountEntity account = iboxAccountCache.getById(accountId);
        if (account != null) {
            return account;
        }
        account = iboxAccountService.getById(accountId);
        if (account != null) {
            iboxAccountCache.put(account);
        }
        return account;
    }

    private SyntheticTaskRes buildTaskRes(SyntheticTaskEntity entity) {
        SyntheticTaskRes res = new SyntheticTaskRes();
        BeanUtils.copyProperties(entity, res);
        List<Long> accountIds = parseLongValues(entity.getAccountIds());
        res.setAccountIds(accountIds);
        res.setAccountNames(buildAccountNames(accountIds));
        res.setMaterialAlbumIds(parseLongValues(entity.getMaterialAlbumIds()));
        return res;
    }

    private SyntheticTaskRecordRes buildRecordRes(SyntheticTaskRecordEntity entity) {
        SyntheticTaskRecordRes res = new SyntheticTaskRecordRes();
        BeanUtils.copyProperties(entity, res);
        IboxAccountEntity account = getAccount(entity.getAccountId());
        if (account != null) {
            res.setAccountName(account.getAccountName());
        }
        return res;
    }

    private List<String> buildAccountNames(List<Long> accountIds) {
        if (CollectionUtils.isEmpty(accountIds)) {
            return Collections.emptyList();
        }
        return accountIds.stream().map(this::getAccount).filter(Objects::nonNull).map(account -> StringUtils.hasText(account.getPhone()) ? account.getAccountName() + "(" + account.getPhone() + ")" : account.getAccountName() + "(ID:" + account.getId() + ")").toList();
    }

    private List<Long> parseLongValues(String values) {
        if (!StringUtils.hasText(values)) {
            return new ArrayList<>();
        }
        return Arrays.stream(values.split(",")).map(String::trim).filter(StringUtils::hasText).distinct().map(value -> {
            try {
                return Long.valueOf(value);
            } catch (NumberFormatException ex) {
                log.warn("【活动合成任务】解析数值失败，value:{}", value, ex);
                return null;
            }
        }).filter(Objects::nonNull).toList();
    }

    private String joinLongValues(List<Long> values) {
        if (CollectionUtils.isEmpty(values)) {
            return null;
        }
        return values.stream().filter(Objects::nonNull).map(String::valueOf).collect(Collectors.collectingAndThen(Collectors.toCollection(LinkedHashSet::new), list -> String.join(",", list)));
    }

    private String normalizeMaterialStrategy(String materialStrategy) {
        if (!StringUtils.hasText(materialStrategy)) {
            return MATERIAL_STRATEGY_MANUAL;
        }
        if (MATERIAL_STRATEGY_AUTO_MATCH.equalsIgnoreCase(materialStrategy)) {
            return MATERIAL_STRATEGY_AUTO_MATCH;
        }
        return MATERIAL_STRATEGY_MANUAL;
    }

    private LocalDateTime ofMillis(Long millis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
    }

    private String defaultMessage(String value, String defaultValue) {
        return StringUtils.hasText(value) ? value : defaultValue;
    }

    private void sendSuccessFeishuMessage(SyntheticTaskEntity task, IboxAccountEntity account, int successCount, String serverTaskId) {
        try {
            String accountText = account == null ? "-" : (StringUtils.hasText(account.getPhone()) ? account.getAccountName() + "(" + account.getPhone() + ")" : account.getAccountName() + "(ID:" + account.getId() + ")");
            String message = "iBox活动合成成功" + "，活动：" + defaultMessage(task.getActivityName(), "-") + "，通道：" + defaultMessage(task.getChannelName(), "-") + "，任务ID：" + task.getId() + "，服务端任务ID：" + serverTaskId + "，账号：" + accountText + "，成功次数：" + successCount + "/" + (task.getMaxSyntheticCount() == null ? "-" : task.getMaxSyntheticCount());
            feishuMessageUtil.sendText(message);
        } catch (Exception ex) {
            log.warn("【活动合成任务】发送飞书通知失败，taskId:{}, accountId:{}", task.getId(), account == null ? null : account.getId(), ex);
        }
    }

    private boolean isSuccess(IboxApiResponse<?> response) {
        return response != null && response.getCode() != null && response.getCode() == 0;
    }

    @Data
    @AllArgsConstructor
    private static class PreparedExecutionContext {
        private Long taskId;
        private Long accountId;
        private IboxAccountEntity account;
        private SyntheticCenterRes center;
        private List<Long> materialIds;
        private SyntheticSubmitReq submitReq;
        private long preparedAtMillis;
    }
}
