package com.mcarplay.app.carlife

/** 每轮 CarLife 会话独立统计。报文、触点与实际发往触摸通道的动作数量可能不同。 */
internal class TouchDeliveryStats {
    private var reports = 0
    private var contacts = 0
    private var mapped = 0
    private var notReady = 0
    private var noSocket = 0
    private var down = 0
    private var move = 0
    private var up = 0
    private var failed = 0
    private var maxWriteNs = 0L

    @Synchronized
    fun report(
        received: Int,
        accepted: Int,
    ) {
        reports++
        contacts += received
        mapped += accepted
    }

    @Synchronized
    fun notReady() {
        notReady++
    }

    @Synchronized
    fun noSocket() {
        noSocket++
    }

    @Synchronized
    fun wrote(
        command: CarLifeWireTouch,
        success: Boolean,
        elapsedNs: Long,
    ) {
        maxWriteNs = maxOf(maxWriteNs, elapsedNs)
        if (!success) {
            failed++
            return
        }
        when (command.serviceType) {
            CarLifeProtocol.TOUCH_DOWN -> down++
            CarLifeProtocol.TOUCH_MOVE -> move++
            CarLifeProtocol.TOUCH_UP -> up++
            CarLifeProtocol.TOUCH_ACTION ->
                when (command.action and 0xff) {
                    CarLifeProtocol.TouchAction.DOWN, CarLifeProtocol.TouchAction.POINTER_DOWN -> down++
                    CarLifeProtocol.TouchAction.MOVE -> move++
                    CarLifeProtocol.TouchAction.UP, CarLifeProtocol.TouchAction.POINTER_UP -> up++
                }
        }
    }

    @Synchronized
    fun summary(): String =
        "reports=$reports contacts=$contacts mapped=$mapped notReady=$notReady noSocket=$noSocket " +
            "downOk=$down moveOk=$move upOk=$up failed=$failed maxWriteMs=${maxWriteNs / 1_000_000}"
}
