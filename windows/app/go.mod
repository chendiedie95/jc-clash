module miniclash

go 1.27

require (
	github.com/chendiedie95/jc-core v0.0.0
	github.com/getlantern/systray v1.2.2
	github.com/go-ole/go-ole v1.3.0
	github.com/gorilla/websocket v1.5.3
	github.com/hajimehoshi/go-mp3 v0.3.4
	github.com/makiuchi-d/gozxing v0.1.1
	github.com/skip2/go-qrcode v0.0.0-20200617195104-da1b6568686e
	github.com/ulikunitz/xz v0.5.18
	golang.org/x/sys v0.51.0
	gopkg.in/yaml.v3 v3.0.1
	miniclash/mitm v0.0.0
)

require (
	github.com/andybalholm/brotli v1.0.6 // indirect
	github.com/getlantern/context v0.0.0-20190109183933-c447772a6520 // indirect
	github.com/getlantern/errors v0.0.0-20190325191628-abdb3e3e36f7 // indirect
	github.com/getlantern/golog v0.0.0-20190830074920-4ef2e798c2d7 // indirect
	github.com/getlantern/hex v0.0.0-20190417191902-c6586a6fe0b7 // indirect
	github.com/getlantern/hidden v0.0.0-20190325191715-f02dbb02be55 // indirect
	github.com/getlantern/ops v0.0.0-20190325191751-d70cb0d6f85f // indirect
	github.com/go-stack/stack v1.8.0 // indirect
	github.com/klauspost/compress v1.20.1 // indirect
	github.com/metacubex/utls v1.8.7 // indirect
	github.com/molecule-man/go-brrr v1.2.0 // indirect
	github.com/oxtoacart/bpool v0.0.0-20190530202638-03653db5a59c // indirect
	github.com/refraction-networking/utls v1.8.3-0.20261118233537-360383f893fb // indirect
	github.com/sagernet/quic-go v0.61.0-sing-box-mod.6 // indirect
	github.com/sagernet/sing-quic v0.7.1 // indirect
	github.com/zeebo/blake3 v0.3.0 // indirect
	golang.org/x/crypto v0.61.0 // indirect
	golang.org/x/exp v0.0.0-20250911091902-df9299821621 // indirect
	golang.org/x/net v0.65.0 // indirect
	golang.org/x/text v0.45.0 // indirect
	golang.org/x/xerrors v0.0.0-20200804184101-5ec99f83aff1 // indirect
)

replace miniclash/mitm => ./mitm

// 2b 步骤 ①：jc-core（自研核抽象层 coreapi 包）初期用 replace 指到本地
// 工作区；发版前再定走 replace 还是独立版本号（见 DESIGN.md §5.1）。
replace github.com/chendiedie95/jc-core => ../../jc-core
