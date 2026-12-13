package com.ibox.model.req.ibox;

import lombok.Data;

/**
 * 活动合成确认请求。
 */
@Data
public class SyntheticConfirmReq {

    /**
     * 合成通道 ID。
     */
    private Long syntheticId;

    /** submit 返回的服务端任务 ID。 */
    private String taskId;
}
