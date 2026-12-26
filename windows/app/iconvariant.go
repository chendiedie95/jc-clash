// iconvariant.go：图标变体（v2.3.4，B2）。
//
// 猫娘图标换表情/换色：exe 文件自身的图标是编译时嵌死的，运行时换不了；
// 换的是托盘图标与界面标题图标。做法：从内嵌的 jc-icon.ico 里取出
// 256px 的 PNG，整体做色相偏移，再包回 ICO（PNG-in-ICO，Vista+ 支持），
// 托盘用 systray.SetIcon 换上；界面标题图标用 CSS filter hue-rotate 同步。

package main

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"math"
)

// iconHueShift：各变体的色相偏移（度；原图标是蓝色 ~210°）。
var iconHueShift = map[string]float64{
	"blue":   0,
	"pink":   120, // 蓝 → 粉（~330°）
	"green":  -70, // 蓝 → 绿（~140°）
	"purple": 60,  // 蓝 → 紫（~270°）
	"orange": 180, // 蓝 → 橙（~30°）
}

// tintIconPNG：把 ICO 里的最大 PNG 取出来做色相偏移，包回 ICO 返回。
// 输入必须是 .ico 文件字节；找不到 PNG 入口时返回错误。
func tintIconPNG(ico []byte, hueShift float64) ([]byte, error) {
	if len(ico) < 6 {
		return nil, fmt.Errorf("图标文件太小")
	}
	count := int(binary.LittleEndian.Uint16(ico[4:6]))
	if count <= 0 || len(ico) < 6+count*16 {
		return nil, fmt.Errorf("图标文件格式不对")
	}
	// 找最大的 PNG 入口（width 字节 0 表示 256）
	bestOff, bestSize, bestW, bestH := -1, 0, 0, 0
	for i := 0; i < count; i++ {
		e := ico[6+i*16 : 6+(i+1)*16]
		w, h := int(e[0]), int(e[1])
		if w == 0 {
			w = 256
		}
		if h == 0 {
			h = 256
		}
		size := int(binary.LittleEndian.Uint32(e[8:12]))
		off := int(binary.LittleEndian.Uint32(e[12:16]))
		if off+size > len(ico) || size < 8 {
			continue
		}
		if !bytes.Equal(ico[off:off+8], []byte{0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}) {
			continue
		}
		if w*h > bestW*bestH {
			bestOff, bestSize, bestW, bestH = off, size, w, h
		}
	}
	if bestOff < 0 {
		return nil, fmt.Errorf("图标里没有 PNG 格式的图")
	}
	img, err := png.Decode(bytes.NewReader(ico[bestOff : bestOff+bestSize]))
	if err != nil {
		return nil, fmt.Errorf("图标 PNG 解码失败: %v", err)
	}
	shifted := hueShiftImage(img, hueShift)
	var buf bytes.Buffer
	if err := png.Encode(&buf, shifted); err != nil {
		return nil, fmt.Errorf("图标 PNG 编码失败: %v", err)
	}
	return buildICOFromPNG(buf.Bytes(), bestW, bestH), nil
}

// buildICOFromPNG：单张 PNG 包成 ICO（PNG-in-ICO）。
func buildICOFromPNG(pngData []byte, width, height int) []byte {
	var buf bytes.Buffer
	// ICONDIR：reserved=0, type=1, count=1
	_ = binary.Write(&buf, binary.LittleEndian, uint16(0))
	_ = binary.Write(&buf, binary.LittleEndian, uint16(1))
	_ = binary.Write(&buf, binary.LittleEndian, uint16(1))
	// ICONDIRENTRY：width/height（256 用 0 表示），colors=0，reserved=0，
	// planes=1，bitcount=32，size，offset=22
	wb, hb := byte(width), byte(height)
	if width >= 256 {
		wb = 0
	}
	if height >= 256 {
		hb = 0
	}
	buf.WriteByte(wb)
	buf.WriteByte(hb)
	buf.WriteByte(0)
	buf.WriteByte(0)
	_ = binary.Write(&buf, binary.LittleEndian, uint16(1))
	_ = binary.Write(&buf, binary.LittleEndian, uint16(32))
	_ = binary.Write(&buf, binary.LittleEndian, uint32(len(pngData)))
	_ = binary.Write(&buf, binary.LittleEndian, uint32(22))
	buf.Write(pngData)
	return buf.Bytes()
}

// hueShiftImage：整张图色相偏移（度），透明通道不动。
func hueShiftImage(img image.Image, shift float64) image.Image {
	b := img.Bounds()
	out := image.NewNRGBA(image.Rect(0, 0, b.Dx(), b.Dy()))
	shift = math.Mod(shift, 360)
	if shift < 0 {
		shift += 360
	}
	for y := 0; y < b.Dy(); y++ {
		for x := 0; x < b.Dx(); x++ {
			r, g, bl, a := img.At(b.Min.X+x, b.Min.Y+y).RGBA()
			h, s, l := rgbToHsl(uint8(r>>8), uint8(g>>8), uint8(bl>>8))
			h = math.Mod(h+shift, 360)
			nr, ng, nb := hslToRgb(h, s, l)
			out.SetNRGBA(x, y, color.NRGBA{R: nr, G: ng, B: nb, A: uint8(a >> 8)})
		}
	}
	return out
}

func rgbToHsl(r, g, b uint8) (h, s, l float64) {
	rf, gf, bf := float64(r)/255, float64(g)/255, float64(b)/255
	max, min := math.Max(rf, math.Max(gf, bf)), math.Min(rf, math.Min(gf, bf))
	l = (max + min) / 2
	if max == min {
		return 0, 0, l
	}
	d := max - min
	if l > 0.5 {
		s = d / (2 - max - min)
	} else {
		s = d / (max + min)
	}
	switch max {
	case rf:
		h = (gf - bf) / d
		if gf < bf {
			h += 6
		}
	case gf:
		h = (bf-rf)/d + 2
	default:
		h = (rf-gf)/d + 4
	}
	return h * 60, s, l
}

func hslToRgb(h, s, l float64) (r, g, b uint8) {
	h = math.Mod(h, 360)
	if h < 0 {
		h += 360
	}
	if s == 0 {
		v := uint8(math.Round(l * 255))
		return v, v, v
	}
	var q float64
	if l < 0.5 {
		q = l * (1 + s)
	} else {
		q = l + s - l*s
	}
	p := 2*l - q
	hk := h / 360
	f := func(t float64) float64 {
		if t < 0 {
			t++
		}
		if t > 1 {
			t--
		}
		switch {
		case t < 1.0/6:
			return p + (q-p)*6*t
		case t < 0.5:
			return q
		case t < 2.0/3:
			return p + (q-p)*(2.0/3-t)*6
		default:
			return p
		}
	}
	return uint8(math.Round(f(hk+1.0/3) * 255)),
		uint8(math.Round(f(hk) * 255)),
		uint8(math.Round(f(hk-1.0/3) * 255))
}
