package com.hengde.activity.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengde.activity.entity.ActivityLeader;

/**
 * 活动现场负责人 Mapper。
 *
 * @author hengde
 */
public interface ActivityLeaderMapper extends BaseMapper<ActivityLeader> {
    @org.apache.ibatis.annotations.Update("""
            UPDATE activity_leader SET is_deleted=0, assigned_time=#{assignedTime},
                assigned_by=#{assignedBy}, update_time=NOW()
            WHERE activity_id=#{activityId} AND leader_type=#{leaderType} AND is_deleted=1
              AND (volunteer_id=#{volunteerId} OR admin_user_id=#{adminUserId})
            """)
    int restore(ActivityLeader leader);

}
