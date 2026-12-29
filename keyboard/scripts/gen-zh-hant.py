#!/usr/bin/env python3
"""Generate Traditional Chinese (zh-Hant) keyboard strings from Simplified.

Reads app/src/main/res/values-zh-rCN/strings.xml in a FlorisBoard tree and
writes app/src/main/res/values-b+zh+Hant/strings.xml next to it. Only CJK
characters are converted; XML structure, keys, placeholders and escapes are
preserved byte for byte outside the converted characters.

Conversion uses the phrase/character table embedded below, derived with
OpenCC (s2twp) from the pinned tree's Simplified strings, so the result is
reproducible offline with no extra dependency. If OpenCC is installed it is
used instead and covers any new characters; without it, characters missing
from the table are left as-is. When the pinned
FlorisBoard commit moves, regenerate the table from the new Simplified
strings with OpenCC s2twp and update it here.

Usage: gen-zh-hant.py <florisboard-tree-root>
"""
import pathlib
import sys

PHRASES = {'连接': '連線', '软件': '軟體', '默认': '預設', '设置': '設定', '键盘': '鍵盤', '智能体': '智慧體', '应用': '應用', '文件': '檔案', '数据': '資料', '信息': '資訊', '用户': '使用者', '显示': '顯示', '选择': '選擇', '刷新': '重新整理', '当前': '當前', '输入': '輸入', '删除': '刪除', '复制': '複製', '粘贴': '貼上', '搜索': '搜尋', '历史': '歷史', '主题': '主題', '语言': '語言', '布局': '佈局', '手势': '手勢', '声音': '聲音', '振动': '振動', '权限': '許可權', '备份': '備份', '恢复': '恢復', '导入': '匯入', '导出': '匯出', '隐私': '隱私', '关于': '關於', '帮助': '幫助', '反馈': '反饋', '问题': '問題', '错误': '錯誤', '失败': '失敗', '确认': '確認', '保存': '儲存', '编辑': '編輯', '添加': '新增', '启用': '啟用', '开启': '開啟', '关闭': '關閉', '打开': '開啟', '开始': '開始', '暂停': '暫停', '运行': '執行', '加载': '載入', '下载': '下載', '发送': '傳送', '消息': '訊息', '对话': '對話', '图片': '圖片', '视频': '影片', '音频': '音訊', '时间': '時間', '小时': '小時'}
CHARS = {'与': '與', '专': '專', '丢': '丟', '两': '兩', '个': '個', '为': '為', '么': '麼', '义': '義', '习': '習', '于': '於', '仅': '僅', '从': '從', '们': '們', '优': '優', '会': '會', '传': '傳', '体': '體', '储': '儲', '关': '關', '内': '內', '写': '寫', '决': '決', '况': '況', '击': '擊', '则': '則', '创': '創', '删': '刪', '别': '別', '务': '務', '动': '動', '势': '勢', '协': '協', '单': '單', '历': '歷', '参': '參', '双': '雙', '发': '發', '变': '變', '叠': '疊', '号': '號', '后': '後', '吗': '嗎', '启': '啟', '员': '員', '响': '響', '围': '圍', '国': '國', '图': '圖', '圆': '圓', '坏': '壞', '块': '塊', '声': '聲', '处': '處', '备': '備', '复': '復', '够': '夠', '头': '頭', '夹': '夾', '学': '學', '实': '實', '宽': '寬', '对': '對', '导': '導', '将': '將', '尝': '嘗', '层': '層', '属': '屬', '币': '幣', '帜': '幟', '带': '帶', '帮': '幫', '并': '並', '库': '庫', '应': '應', '开': '開', '异': '異', '弃': '棄', '弹': '彈', '强': '強', '当': '當', '录': '錄', '径': '徑', '态': '態', '悬': '懸', '户': '戶', '执': '執', '扩': '擴', '护': '護', '报': '報', '担': '擔', '择': '擇', '损': '損', '换': '換', '据': '據', '数': '數', '断': '斷', '无': '無', '旧': '舊', '时': '時', '显': '顯', '暂': '暫', '杂': '雜', '权': '權', '条': '條', '来': '來', '标': '標', '栏': '欄', '样': '樣', '档': '檔', '检': '檢', '横': '橫', '欢': '歡', '没': '沒', '浅': '淺', '测': '測', '浏': '瀏', '温': '溫', '游': '遊', '溃': '潰', '滚': '滾', '滤': '濾', '点': '點', '状': '狀', '环': '環', '现': '現', '电': '電', '盖': '蓋', '盘': '盤', '着': '著', '码': '碼', '确': '確', '离': '離', '种': '種', '称': '稱', '稳': '穩', '筛': '篩', '签': '籤', '类': '類', '紧': '緊', '红': '紅', '级': '級', '纯': '純', '纵': '縱', '线': '線', '组': '組', '细': '細', '终': '終', '经': '經', '绑': '綁', '结': '結', '绘': '繪', '给': '給', '统': '統', '继': '繼', '续': '續', '维': '維', '绿': '綠', '编': '編', '缩': '縮', '网': '網', '联': '聯', '肤': '膚', '节': '節', '范': '範', '荐': '薦', '获': '獲', '蓝': '藍', '虑': '慮', '装': '裝', '见': '見', '规': '規', '视': '視', '览': '覽', '觉': '覺', '触': '觸', '计': '計', '认': '認', '讨': '討', '让': '讓', '议': '議', '讯': '訊', '记': '記', '许': '許', '论': '論', '设': '設', '访': '訪', '证': '證', '识': '識', '词': '詞', '译': '譯', '试': '試', '话': '話', '询': '詢', '该': '該', '详': '詳', '语': '語', '误': '誤', '请': '請', '调': '調', '谢': '謝', '败': '敗', '货': '貨', '贴': '貼', '资': '資', '赖': '賴', '踪': '蹤', '轨': '軌', '转': '轉', '软': '軟', '载': '載', '辅': '輔', '辑': '輯', '输': '輸', '边': '邊', '达': '達', '过': '過', '运': '運', '还': '還', '这': '這', '进': '進', '连': '連', '迟': '遲', '迹': '跡', '适': '適', '选': '選', '递': '遞', '邮': '郵', '释': '釋', '里': '裡', '钮': '鈕', '链': '鏈', '销': '銷', '锁': '鎖', '错': '錯', '键': '鍵', '长': '長', '闭': '閉', '问': '問', '间': '間', '阈': '閾', '阴': '陰', '险': '險', '随': '隨', '隐': '隱', '难': '難', '静': '靜', '页': '頁', '顶': '頂', '项': '項', '顺': '順', '须': '須', '预': '預', '频': '頻', '题': '題', '颜': '顏', '风': '風', '饮': '飲', '饰': '飾', '饱': '飽', '馈': '饋', '验': '驗', '骤': '驟', '齐': '齊'}


def convert(text):
    try:
        from opencc import OpenCC
        return OpenCC("s2twp").convert(text), 0
    except ImportError:
        pass
    for src in sorted(PHRASES, key=len, reverse=True):
        text = text.replace(src, PHRASES[src])
    out = [CHARS.get(ch, ch) for ch in text]
    return "".join(out), 0


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    root = pathlib.Path(sys.argv[1])
    src = root / "app/src/main/res/values-zh-rCN/strings.xml"
    dst = root / "app/src/main/res/values-b+zh+Hant/strings.xml"
    if not src.is_file():
        print(f"error: {src} not found", file=sys.stderr)
        return 1
    converted, unknown = convert(src.read_text(encoding="utf-8"))
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_text(converted, encoding="utf-8")
    print(f"wrote {dst} ({len(converted.encode())} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
