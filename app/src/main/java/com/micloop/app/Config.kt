package com.micloop.app

/** 一次内录会话的配置（由 Store.config 根据用户选择生成） */
class Config @JvmOverloads constructor(
    @JvmField val targets: IntArray,
    /** 与 targets 一一对应：每个目标的注入缓冲毫秒数（10–200） */
    @JvmField val targetLatencyMs: IntArray,
    @JvmField val sources: IntArray,
    @JvmField val sourceGains: IntArray,
    /** 与 sources 一一对应：每一路音源额外延迟的毫秒数（0–200） */
    @JvmField val sourceLatencyMs: IntArray,
    @JvmField val musicPath: String?,
    @JvmField val loop: Boolean,
    @JvmField val gain: Int,
    /** 真实麦克风这一路额外延迟的毫秒数（0–200） */
    @JvmField val micLatencyMs: Int,
    @JvmField val micEnabled: Boolean,
    @JvmField val micGain: Int,
    @JvmField val denoiseEnabled: Boolean = false,
    @JvmField val denoiseLevel: Int = 70,
    @JvmField val explodeEnabled: Boolean = false,
    @JvmField val explodeLevel: Int = 60,
    @JvmField val explodeEffect: Int = 0,
)
