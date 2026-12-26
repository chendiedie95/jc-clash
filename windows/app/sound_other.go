//go:build !windows

package main

import "errors"

// 非 Windows 平台没有音效播放：play 直接返回错误，调用方静默跳过；
// muted 恒为 false（不影响决策逻辑的单测）。
type stubSoundPlayer struct{}

func newPlatformSoundPlayer() soundPlayer { return &stubSoundPlayer{} }

func (p *stubSoundPlayer) play(mp3 []byte) error {
	return errors.New("当前平台不支持播放音效")
}

func (p *stubSoundPlayer) muted() bool { return false }
