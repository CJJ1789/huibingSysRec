package com.micloop.app

/** 一次内录会话的配置（由 Store.config 根据用户选择生成） */
class Config @JvmOverloads constructor(
    @JvmField val targets: IntArray,
    @JvmField val sources: IntArray,
    @JvmField val sourceGains: IntArray,
    @JvmField val musicPath: String?,
    @JvmField val loop: Boolean,
    @JvmField val gain: Int,
    @JvmField val micEnabled: Boolean,
    @JvmField val micGain: Int,
    @JvmField val denoiseEnabled: Boolean = false,
    @JvmField val denoiseLevel: Int = 70,
    @JvmField val explodeEnabled: Boolean = false,
    @JvmField val explodeLevel: Int = 60,
    @JvmField val explodeEffect: Int = 0,
)
