package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Query

/** SSH 主机平台自动探测的回写入口，与主 DAO 分开避免单接口函数数膨胀。 */
@Dao
interface SshHostPlatformDao {
    /**
     * 记录自动探测到的平台（LINUX / WINDOWS）：只写 platform 仍为 AUTO 的行，
     * 用户手动选过的平台不被探测覆盖；手动改回 AUTO 后下次连接重新探测。
     * 只改一列，不碰整行。返回实际更新的行数。
     */
    @Query(
        "UPDATE ssh_hosts SET platform = :platform " +
            "WHERE name = :name AND platform = 'AUTO'"
    )
    suspend fun recordDetectedPlatform(name: String, platform: String): Int
}
