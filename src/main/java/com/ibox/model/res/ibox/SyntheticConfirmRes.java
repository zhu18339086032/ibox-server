package com.ibox.model.res.ibox;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class SyntheticConfirmRes {
    private Long total;
    private Long syntheticNum;
    private Long aboutTargetNum;
}
