package com.hengde.activity.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/** 负责人直接评价负责的活动，不要求有报名或考勤记录。 */
@Data
public class LeaderActivityReviewDTO {
    @NotNull(message = "活动评分不能为空")
    @Min(value = 1, message = "活动评分范围 1~5")
    @Max(value = 5, message = "活动评分范围 1~5")
    private Integer activityScore;

    @Size(max = 512, message = "评价留言不超过 512 字")
    private String comment;

    @Size(max = 9, message = "图片最多 9 张")
    private List<String> imageUrls;
    private String videoUrl;
    private boolean syncCommunity;
}
