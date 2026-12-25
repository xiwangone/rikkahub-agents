package me.rerere.rikkahub.data.db.fts

import android.content.Context
import java.io.File
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.workspace.deleteRecursivelyNoFollow

object SimpleDictManager {

    private const val TAG = "SimpleDictManager"
    private const val DICT_ASSET_DIR = "simple_dict"
    private const val VERSION_FILE = "version.txt"

    // 与 assets 中的词典版本对齐，更新词典时递增此值（v2：清理未引用的 pos_dict 与全量 idf.utf8）
    private const val CURRENT_VERSION = 2

    /**
     * 将 assets/simple_dict 解压到 files/simple_dict，返回词典目录。
     * 已是最新版本时直接返回，无需重复拷贝。
     * 可在任意线程调用。
     */
    fun extractDict(context: Context): File {
        val destDir = File(context.filesDir, DICT_ASSET_DIR)
        val versionFile = File(destDir, VERSION_FILE)

        if (versionFile.exists() && versionFile.readText().trim().toIntOrNull() == CURRENT_VERSION) {
            return destDir
        }

        // 删失败不能静默：旧版残留文件（v2 已清理的 pos_dict 等）会混进新版词典，
        // 而下面的版本号照写最新，下次启动不再重拷。
        if (destDir.exists() && !deleteRecursivelyNoFollow(destDir)) {
            AppLog.w(TAG, "extractDict: could not remove stale dict dir ${destDir.absolutePath}")
        }
        destDir.mkdirs()
        copyAssetDir(context, DICT_ASSET_DIR, destDir)
        // cppjieba::Jieba 构造器会打开 idf.utf8 初始化 KeywordExtractor，但 libsimple 的
        // jieba_query 仅调用 MixSegment::Cut，从不使用 TF-IDF；写入单行有效占位即可满足构造，
        // 省去 5.86MB 磁盘占用与约 24MB 的 C++ unordered_map 内存常驻。
        val idfFile = File(destDir, "idf.utf8")
        idfFile.writeText("的 1.0\n")
        versionFile.writeText(CURRENT_VERSION.toString())
        return destDir
    }

    private fun copyAssetDir(context: Context, assetPath: String, destDir: File) {
        val assets = context.assets.list(assetPath) ?: return
        for (name in assets) {
            val childAsset = "$assetPath/$name"
            val destFile = File(destDir, name)
            val children = context.assets.list(childAsset)
            if (!children.isNullOrEmpty()) {
                destFile.mkdirs()
                copyAssetDir(context, childAsset, destFile)
            } else {
                context.assets.open(childAsset).use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
    }
}
