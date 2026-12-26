//go:build windows

package main

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"io"
	"time"
	"unsafe"

	"github.com/hajimehoshi/go-mp3"
	"golang.org/x/sys/windows"
)

// Windows 音效播放：go-mp3 纯 Go 解码（无 cgo）→ winmm waveOut 播 PCM。
// go-mp3 永远输出双声道 16 位 PCM，采样率取自解码器。

var winmmDLL = windows.NewLazySystemDLL("winmm.dll")

var (
	procWaveOutOpen            = winmmDLL.NewProc("waveOutOpen")
	procWaveOutPrepareHeader   = winmmDLL.NewProc("waveOutPrepareHeader")
	procWaveOutWrite           = winmmDLL.NewProc("waveOutWrite")
	procWaveOutUnprepareHeader = winmmDLL.NewProc("waveOutUnprepareHeader")
	procWaveOutClose           = winmmDLL.NewProc("waveOutClose")
	procMixerGetNumDevs        = winmmDLL.NewProc("mixerGetNumDevs")
	procMixerOpen              = winmmDLL.NewProc("mixerOpen")
	procMixerClose             = winmmDLL.NewProc("mixerClose")
	procMixerGetLineInfo       = winmmDLL.NewProc("mixerGetLineInfoA")
	procMixerGetLineControls   = winmmDLL.NewProc("mixerGetLineControlsA")
	procMixerGetControlDetails = winmmDLL.NewProc("mixerGetControlDetailsA")
)

// WAVEFORMATEX（PCM，18 字节）
type waveFormatEx struct {
	FormatTag      uint16
	Channels       uint16
	SamplesPerSec  uint32
	AvgBytesPerSec uint32
	BlockAlign     uint16
	BitsPerSample  uint16
	Size           uint16
}

// WAVEHDR（64 位下 48 字节）
type waveHdr struct {
	Data          uintptr
	BufferLength  uint32
	BytesRecorded uint32
	User          uintptr
	Flags         uint32
	Loops         uint32
	Next          uintptr
	Reserved      uintptr
}

type windowsSoundPlayer struct{}

func newPlatformSoundPlayer() soundPlayer { return &windowsSoundPlayer{} }

func (p *windowsSoundPlayer) play(mp3data []byte) error {
	dec, err := mp3.NewDecoder(bytes.NewReader(mp3data))
	if err != nil {
		return fmt.Errorf("MP3 解码器创建失败: %v", err)
	}
	rate := dec.SampleRate()
	if rate <= 0 {
		return fmt.Errorf("MP3 采样率无效")
	}
	pcm, err := io.ReadAll(dec)
	if err != nil {
		return fmt.Errorf("MP3 解码失败: %v", err)
	}
	if len(pcm) == 0 {
		return fmt.Errorf("MP3 解码为空")
	}
	format := &waveFormatEx{
		FormatTag:      1, // WAVE_FORMAT_PCM
		Channels:       2,
		SamplesPerSec:  uint32(rate),
		AvgBytesPerSec: uint32(rate * 4),
		BlockAlign:     4,
		BitsPerSample:  16,
	}
	var hwo uintptr
	r, _, _ := procWaveOutOpen.Call(
		uintptr(unsafe.Pointer(&hwo)),
		uintptr(0xFFFFFFFF), // WAVE_MAPPER
		uintptr(unsafe.Pointer(format)),
		0, 0, 0, // CALLBACK_NULL
	)
	if r != 0 {
		return fmt.Errorf("打开音频设备失败 (%d)", r)
	}
	defer procWaveOutClose.Call(hwo)
	hdr := &waveHdr{Data: uintptr(unsafe.Pointer(&pcm[0])), BufferLength: uint32(len(pcm))}
	hdrSize := uintptr(unsafe.Sizeof(*hdr))
	r, _, _ = procWaveOutPrepareHeader.Call(hwo, uintptr(unsafe.Pointer(hdr)), hdrSize)
	if r != 0 {
		return fmt.Errorf("准备音频头失败 (%d)", r)
	}
	defer procWaveOutUnprepareHeader.Call(hwo, uintptr(unsafe.Pointer(hdr)), hdrSize)
	r, _, _ = procWaveOutWrite.Call(hwo, uintptr(unsafe.Pointer(hdr)), hdrSize)
	if r != 0 {
		return fmt.Errorf("播放失败 (%d)", r)
	}
	// 等播完再关设备：按 PCM 长度算时长，多留 200ms
	dur := time.Duration(len(pcm)) * time.Second / time.Duration(rate*4)
	time.Sleep(dur + 200*time.Millisecond)
	return nil
}

// ---- 系统静音检测（winmm 混音器 API，无 COM、无 cgo） ----

const (
	mixerGetLineInfoComponentType     = 0x3
	mixerLineComponentTypeDstSpeakers = 0x4
	mixerGetLineControlsOneByType     = 0x2
	mixerControlControlTypeMute       = 0x20010002
	mixerGetControlDetailsValue       = 0x0
)

// muted 查系统主输出是否静音。查不到（没有混音设备等）返回 false，
// 让播放照常走——系统真静音时播了也听不见，不会吵到人。
func (p *windowsSoundPlayer) muted() bool {
	m, ok := systemMuted()
	if !ok {
		return false
	}
	return m
}

// systemMuted 用混音器 API 读扬声器主输出的 MUTE 控制。
// 返回（是否静音，是否查到）；结构体按字节偏移读写，避免对齐问题。
func systemMuted() (bool, bool) {
	n, _, _ := procMixerGetNumDevs.Call()
	if n == 0 {
		return false, false
	}
	var hmx uintptr
	r, _, _ := procMixerOpen.Call(uintptr(unsafe.Pointer(&hmx)), 0, 0, 0, 0)
	if r != 0 {
		return false, false
	}
	defer procMixerClose.Call(hmx)

	// MIXERLINE（168 字节）：cbStruct(0)、dwLineID(12)、dwComponentType(24)、cChannels(28)
	ml := make([]byte, 168)
	binary.LittleEndian.PutUint32(ml[0:], 168)
	binary.LittleEndian.PutUint32(ml[24:], mixerLineComponentTypeDstSpeakers)
	r, _, _ = procMixerGetLineInfo.Call(hmx, uintptr(unsafe.Pointer(&ml[0])), mixerGetLineInfoComponentType)
	if r != 0 {
		return false, false
	}
	lineID := binary.LittleEndian.Uint32(ml[12:])
	nch := binary.LittleEndian.Uint32(ml[28:])
	if nch == 0 {
		nch = 1
	}

	// MIXERCONTROL（148 字节）：cbStruct(0)、dwControlID(4)
	mc := make([]byte, 148)
	binary.LittleEndian.PutUint32(mc[0:], 148)
	// MIXERLINECONTROLS（64 位下 32 字节）：cbStruct(0)、dwLineID(4)、
	// dwControl(8，ONEBYTYPE 时填控制类型)、cControls(12)、cbmxctrl(16)、pamxctrl(24)
	mlc := make([]byte, 32)
	binary.LittleEndian.PutUint32(mlc[0:], 32)
	binary.LittleEndian.PutUint32(mlc[4:], lineID)
	binary.LittleEndian.PutUint32(mlc[8:], mixerControlControlTypeMute)
	binary.LittleEndian.PutUint32(mlc[12:], 1)
	binary.LittleEndian.PutUint32(mlc[16:], 148)
	binary.LittleEndian.PutUint64(mlc[24:], uint64(uintptr(unsafe.Pointer(&mc[0]))))
	r, _, _ = procMixerGetLineControls.Call(hmx, uintptr(unsafe.Pointer(&mlc[0])), mixerGetLineControlsOneByType)
	if r != 0 {
		return false, false
	}
	controlID := binary.LittleEndian.Uint32(mc[4:])

	// MIXERCONTROLDETAILS（64 位下 32 字节）：cbStruct(0)、dwControlID(4)、
	// cChannels(8)、cMultipleItems(12)、cbDetails(16)、paDetails(24)；
	// 每声道一个 MIXERCONTROLDETAILS_BOOLEAN（4 字节）。
	vals := make([]byte, 4*nch)
	mcd := make([]byte, 32)
	binary.LittleEndian.PutUint32(mcd[0:], 32)
	binary.LittleEndian.PutUint32(mcd[4:], controlID)
	binary.LittleEndian.PutUint32(mcd[8:], nch)
	binary.LittleEndian.PutUint32(mcd[12:], 0)
	binary.LittleEndian.PutUint32(mcd[16:], 4)
	binary.LittleEndian.PutUint64(mcd[24:], uint64(uintptr(unsafe.Pointer(&vals[0]))))
	r, _, _ = procMixerGetControlDetails.Call(hmx, uintptr(unsafe.Pointer(&mcd[0])), mixerGetControlDetailsValue)
	if r != 0 {
		return false, false
	}
	for i := uint32(0); i < nch; i++ {
		if binary.LittleEndian.Uint32(vals[i*4:]) != 0 {
			return true, true
		}
	}
	return false, true
}
