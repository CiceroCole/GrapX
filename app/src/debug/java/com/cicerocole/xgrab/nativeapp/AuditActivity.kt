package com.cicerocole.xgrab.nativeapp

/** Foreground host for instrumentation on devices that freeze cached processes. */
class AuditActivity : android.app.Activity() {
    override fun onCreate(state: android.os.Bundle?) {
        super.onCreate(state)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(android.widget.TextView(this).apply {
            text = "GrabX 正在验证媒体索引副本\n原始媒体和数据库保持不变。"
            textSize = 20f
            setPadding(40, 120, 40, 40)
        })
    }
}
