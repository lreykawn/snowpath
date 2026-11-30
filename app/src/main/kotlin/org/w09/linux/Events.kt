package org.w09.linux

/**
 * 长跑任务（解包、下载、刷 recovery）统一往外抛的事件。
 *
 * 放在顶层而不是挂在某个类上，是因为现在有三条长跑路径要共用同一套进度界面：
 * 写卡（Flasher）、下载（Downloader）、刷引导（Uboot）。谁实现谁发事件，
 * 界面只认这四种。
 */
sealed class Event {
    /** 阶段标题。界面上是"最大那行字"，同一时刻只有一条。 */
    data class Step(val text: String) : Event()

    /** 进度。secsLeft <= 0 表示还估不出来。 */
    data class Progress(val percent: Int, val written: Long, val bps: Long, val secsLeft: Long) : Event()

    /** 一行日志。给用户看"到底在干什么"，失败时也是唯一的线索。 */
    data class Log(val line: String) : Event()

    /** 结束。ok=false 时 message 是原因，必须能独立读懂。 */
    data class Done(val ok: Boolean, val message: String) : Event()
}
