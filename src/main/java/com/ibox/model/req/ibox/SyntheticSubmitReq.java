package com.ibox.model.req.ibox;

import lombok.Data;

import java.util.List;

/** 提交合成任务。preferentialAlbumIds 按接口协议发送材料分组 ID。 */
@Data
public class SyntheticSubmitReq {
    private Long syntheticId;
    private Integer syntheticNum;
    private List<Long> preferentialAlbumIds;
}
