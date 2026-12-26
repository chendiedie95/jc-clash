// sound.go：开关音效（v2.3.1）——决策逻辑与平台无关，播放与静音检测在平台文件里。
//
// 音频是小团团 B 站原声剪辑（开“来啦老弟”、关“我要下线了”），只剪她原来说过的话，
// 不做声音克隆/合成；两段 MP3 直接打进 exe，不外挂文件、不改音频内容。
// 规则（与安卓 ToggleSound.kt 同一套）：
//   - 只在用户主动点开关时播（主界面大开关、托盘开关）；启动自动恢复、订阅更新重起、
//     定时开关、TUN 切换重起这些不播——触发点只放在 apiPower 与托盘开关处理里。
//   - 跟系统静音走：系统静音时不播。
//   - 设置里有“开关音效”开关，默认开，关了就不播；选择记在 AppState 里。
//   - 音效绝不能卡住开关：播失败、解码失败都只静默跳过，开关照常开/关。
package main

import (
	_ "embed"
)

//go:embed sounds/toggle_on.mp3
var soundOnMP3 []byte

//go:embed sounds/toggle_off.mp3
var soundOffMP3 []byte

// soundPlayer 是平台相关的播放出口：播一段 MP3、查系统是否静音。
// play 允许返回错误；调用方永远吞掉，绝不影响开关。
type soundPlayer interface {
	play(mp3 []byte) error
	muted() bool
}

// 当前平台的播放器（Windows 有真实现；其他平台是空实现）。测试可替换。
var soundPlayerImpl soundPlayer = newPlatformSoundPlayer()

// soundShouldPlay 音效开关开着、且系统没静音时才播。
func soundShouldPlay(soundOff, muted bool) bool {
	return !soundOff && !muted
}

// soundDataFor 开播开音、关播关音。
func soundDataFor(starting bool) []byte {
	if starting {
		return soundOnMP3
	}
	return soundOffMP3
}

// playToggleSound 用户主动点开关时播一次音效（异步播，绝不卡住开关）。
// 播失败、解码失败都只静默跳过。
func (a *App) playToggleSound(starting bool) {
	if a.state.SoundOff {
		return
	}
	p := soundPlayerImpl
	if p == nil {
		return
	}
	if p.muted() {
		return
	}
	data := soundDataFor(starting)
	go func() {
		_ = p.play(data)
	}()
}
