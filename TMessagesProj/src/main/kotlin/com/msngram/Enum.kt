package com.msngram

enum class ToggleResult {
    ADDED,
    REMOVED,
    LIMIT_REACHED,
}

enum class ThinkingLevel {
    MINIMAL,
    LOW,
}

enum class ChannelBottomButton(val value: Int) {
    MUTE(0),
    DISCUSSION(1),
    HIDDEN(2)
}

enum class StickerShape(val value: Int) {
    DEFAULT(0),
    ROUNDED(1),
    MESSAGE(2)
}
