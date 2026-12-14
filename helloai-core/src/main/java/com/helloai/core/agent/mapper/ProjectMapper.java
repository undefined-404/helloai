package com.helloai.core.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.runtime.workspace.Project;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * `G-066` 云端项目（V167）。
 *
 * <p>并发首建走 {@code ON CONFLICT (repo_url) WHERE deleted = 0 DO NOTHING} + 回查：
 * 唯一索引是<b>部分索引</b>，冲突目标必须带同样的谓词，否则 PostgreSQL 不匹配该索引。
 * 插入 0 行不是错误，表示「别人先建了」——调用方必须回查并复用同一行。</p>
 */
@Mapper
public interface ProjectMapper extends BaseMapper<Project> {

    @Insert("""
            INSERT INTO project (id, name, repo_url, default_branch, credential_binding_id,
                                 deleted, create_by, update_by, create_time, update_time, remark)
            VALUES (#{id}, #{name}, #{repoUrl}, #{defaultBranch}, #{credentialBindingId},
                    0, '', '', now(), now(), '')
            ON CONFLICT (repo_url) WHERE deleted = 0 DO NOTHING
            """)
    int insertIfAbsent(@Param("id") Long id, @Param("name") String name,
                       @Param("repoUrl") String repoUrl, @Param("defaultBranch") String defaultBranch,
                       @Param("credentialBindingId") Long credentialBindingId);

    @Select("SELECT * FROM project WHERE repo_url = #{repoUrl} AND deleted = 0 LIMIT 1")
    Project selectByRepoUrl(@Param("repoUrl") String repoUrl);

    /**
     * 项目下架（软删）——`GT-14-F1` 的<b>唯一</b>软删入口，仅 admin 端点可达。
     *
     * <h2>★为什么手写 SQL 而不用 {@code removeById}</h2>
     * <p>本表为软删保存「下架时刻」，而该时刻<b>就是</b> {@code update_time}（不另开 {@code deleted_at} 列）。
     * MyBatis-Plus 的逻辑删除走的是 {@code Delete} 语句类型，{@code MetaObjectHandler#updateFill}（写
     * {@code updateTime} 的自动填充）在删除路线上<b>是否触发取决于版本实现，不保证</b>。若退化为「不填充」，
     * {@code update_time} 会停在下架前的最后修改时间（可能数月前），回收侧一算就是「早已过期」⇒
     * <b>下架瞬间目录即被删</b>。故这里显式写 {@code update_time = now()}，不依赖任何隐式行为。</p>
     *
     * <p>并发安全：{@code WHERE deleted = 0} 使重复下架返回 0 行（调用方据此判定「已下架」而非再删一次）。</p>
     *
     * @return 受影响行数（1 = 本次下架成功；0 = 不存在或已下架）
     */
    @Update("""
            UPDATE project SET deleted = 1, update_time = now()
            WHERE id = #{id} AND deleted = 0
            """)
    int retireById(@Param("id") Long id);

    /**
     * 读已下架项目的下架时刻（{@code update_time}）。
     *
     * <p><b>必须显式带 {@code deleted = 1}</b>：{@code @TableLogic} 只作用于 MyBatis-Plus 内置方法，
     * 而回收扫描恰恰要读「已软删」的行——用 {@code selectById} 会因框架自动补 {@code deleted = 0}
     * 而永远查不到，表现为「项目下架了但目录永不回收」。</p>
     *
     * @return 下架时刻；项目不存在或未下架 ⇒ {@code null}
     */
    @Select("SELECT update_time FROM project WHERE id = #{id} AND deleted = 1")
    OffsetDateTime selectRetiredTimeById(@Param("id") Long id);

    /** GT-14-F2：全部在线项目（供与用户绑定仓库归一化后做等值匹配）。 */
    @Select("SELECT * FROM project WHERE deleted = 0 ORDER BY id")
    List<Project> selectLive();
}
