package com.ibox.model.res.ibox;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class SyntheticTaskStatusRes {
    private String status;
    // 类型尚未确认，保留原始 JSON 值。
    private JsonNode failCode;
}
