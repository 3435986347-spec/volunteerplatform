package com.hengde.activity.album.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengde.activity.album.entity.ActivityAlbumBatch;
import com.hengde.activity.album.entity.ActivityAlbumPhoto;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/** 相册照片（V74）。 */
public interface ActivityAlbumPhotoMapper extends BaseMapper<ActivityAlbumPhoto> {

    @Update("UPDATE activity_album_photo SET is_deleted = 1, deleted_by = #{adminId}, update_time = NOW() WHERE id = #{id} AND is_deleted = 0")
    int softDelete(@Param("id") Long id, @Param("adminId") Long adminId);

    /** 一批相册的张数、最新一张的 id、最后上传时间（列表页一次查完）。 */
    @Select("<script>SELECT album_id AS albumId, COUNT(*) AS cnt, MAX(id) AS lastId, MAX(create_time) AS lastTime "
            + "FROM activity_album_photo WHERE is_deleted = 0 AND album_id IN "
            + "<foreach collection='albumIds' item='i' open='(' separator=',' close=')'>#{i}</foreach> GROUP BY album_id</script>")
    List<Map<String, Object>> selectStats(@Param("albumIds") Collection<Long> albumIds);

    /** 与批次同一事务。URL 已去重并逐张校验来源，按提交顺序生成照片 id。 */
    @Insert("""
            <script>
            INSERT INTO activity_album_photo
                (album_id, batch_id, uploader_type, uploader_id, url, create_time, update_time, is_deleted)
            VALUES
            <foreach collection="urls" item="url" separator=",">
                (#{batch.albumId}, #{batch.id}, #{batch.uploaderType}, #{batch.uploaderId}, #{url},
                 #{batch.createTime}, #{batch.createTime}, 0)
            </foreach>
            </script>
            """)
    int insertPhotos(@Param("batch") ActivityAlbumBatch batch, @Param("urls") List<String> urls);

    /** 同一份未删除记录上求总数和预览。每批只回传前 limit 张，不把整页的原图地址拉到应用层。 */
    @Select("""
            <script>
            SELECT batch_id AS batchId, url, cnt
            FROM (
                SELECT batch_id, url, COUNT(*) OVER (PARTITION BY batch_id) AS cnt,
                       ROW_NUMBER() OVER (PARTITION BY batch_id ORDER BY id) AS rn
                FROM activity_album_photo
                WHERE is_deleted = 0 AND batch_id IN
                <foreach collection="batchIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            ) ranked
            WHERE rn &lt;= #{limit}
            ORDER BY batch_id, rn
            </script>
            """)
    List<Map<String, Object>> selectBatchPreviews(@Param("batchIds") Collection<Long> batchIds, @Param("limit") int limit);
}
