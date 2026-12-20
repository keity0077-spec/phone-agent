package com.voiceagent.core

/** 화면 캡처 결과. width/height는 Claude에게 보내는 (축소된) 이미지의 픽셀 크기. */
class Screenshot(val jpeg: ByteArray, val width: Int, val height: Int)

/**
 * 휴대폰을 실제로 조작하는 쪽(안드로이드 접근성 서비스)이 구현한다.
 * 모든 좌표는 screenshot()이 돌려준 이미지 기준 픽셀이다. 실제 화면 좌표로 바꾸는 일은 구현 쪽 몫.
 * 각 동작은 사람이 읽을 결과 문장을 돌려주고, 실패하면 "실패:"로 시작하는 문장을 돌려준다.
 */
interface PhoneController {
    fun screenshot(): Screenshot?
    /** 화면의 눌러볼 만한 요소 목록 (번호, 종류, 글자, 중심 좌표). */
    fun describeScreen(): String
    fun tapElement(id: Int): String
    fun tap(x: Int, y: Int): String
    fun longPress(x: Int, y: Int): String
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String
    /** 지금 입력칸(포커스)에 글자를 넣는다. submit이면 키보드의 완료/검색/전송 키를 누른다. */
    fun typeText(text: String, submit: Boolean): String
    /** back, home, recents, notifications */
    fun pressKey(key: String): String
    fun openApp(name: String): String
    fun listApps(): String
    /** 동작 후 화면이 바뀔 시간을 준다. */
    fun waitForSettle(ms: Long)
}

/** 진행 상황 표시와 사용자 확인. askUser는 사용자가 답할 때까지 막힌다(백그라운드 스레드에서 호출됨). */
interface AgentUi {
    fun status(text: String)
    fun askUser(question: String): Boolean
    fun finished(summary: String)
    /** 걸린 시간 같은 부가 정보. 화면에만 보이고 소리로 읽지 않는다. */
    fun stats(text: String) {}
}
