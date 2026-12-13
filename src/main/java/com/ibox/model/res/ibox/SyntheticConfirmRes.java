package com.ibox.model.res.ibox;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class SyntheticConfirmRes {
    private List<ConfirmData> list;
    private Long taskId;
    private Integer total;

}

@Data
class ConfirmData{
    private String groupName;
    private List<Long> tokenIds;
}
