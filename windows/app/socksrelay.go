// socksrelay.go：经核心 SOCKS5 混杂端口中转 TCP / UDP 的中继器（v2.3.5）。
//
// 用途：iperf3 本身不懂代理。要测“走当前节点”的带宽，得把 iperf3 的流量
// 经核心的 SOCKS5（mixPort，mihomo 混杂端口同时支持 SOCKS5）中转出去：
//   - TCP：本机起一个 TCP 监听，iperf3 连它；每条连接在 SOCKS5 上做一次
//     CONNECT 到目标服务器，两边对泵。iperf3 的控制连接与多条并行数据流
//     都是普通 TCP，走这条路全通。
//   - UDP：iperf3 的 UDP 模式是一条 TCP 控制连接 + UDP 数据包。本机起一个
//     UDP 监听，iperf3 的 UDP 包先到这里，再经 SOCKS5 UDP ASSOCIATE 转给
//     目标服务器；回包去 SOCKS 头后还给 iperf3。控制连接同样走 TCP 中继。
//
// 只中转 iperf3 测速这一件事，不做通用代理。目标服务器与端口由调用方指定，
// 不出本机的部分只到核心的 SOCKS5 端口（127.0.0.1），其余流量由核心按
// 用户规则走节点。纯 Go、平台无关，Linux 单测能覆盖全套逻辑；
// Windows 上只是换个二进制名（iperf3.exe），中继逻辑同一份。

package main

import (
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"sync"
	"syscall"
	"time"
)

const (
	socksConnectTimeout = 10 * time.Second
	socksRelayIdle      = 90 * time.Second
)

// socks5DialTCP：经 viaAddr（核心 SOCKS5）向目标建一条 TCP 连接。
// 只做无认证 SOCKS5（mihomo 混杂端口默认无认证）。
func socks5DialTCP(viaAddr, targetHost string, targetPort int) (net.Conn, error) {
	conn, err := net.DialTimeout("tcp", viaAddr, socksConnectTimeout)
	if err != nil {
		return nil, fmt.Errorf("连不上本地 SOCKS5（%s）: %v", viaAddr, err)
	}
	if err := socks5Handshake(conn, targetHost, targetPort); err != nil {
		conn.Close()
		return nil, err
	}
	return conn, nil
}

// socks5Handshake：在已建立的 TCP 连接上走 SOCKS5 握手 + CONNECT。
func socks5Handshake(conn net.Conn, targetHost string, targetPort int) error {
	_ = conn.SetDeadline(time.Now().Add(socksConnectTimeout))
	defer conn.SetDeadline(time.Time{})
	// 握手：VER=5, NMETHODS=1, METHODS=[0x00 无认证]
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		return fmt.Errorf("SOCKS5 握手发送失败: %v", err)
	}
	resp := make([]byte, 2)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return fmt.Errorf("SOCKS5 握手无响应: %v", err)
	}
	if resp[0] != 0x05 || resp[1] != 0x00 {
		return fmt.Errorf("SOCKS5 握手被拒（VER=%d METHOD=%d）", resp[0], resp[1])
	}
	// CONNECT 请求：VER=5, CMD=1, RSV=0, ATYP=3（域名）, LEN, HOST, PORT
	host := []byte(targetHost)
	req := make([]byte, 0, 7+len(host))
	req = append(req, 0x05, 0x01, 0x00, 0x03, byte(len(host)))
	req = append(req, host...)
	req = append(req, byte(targetPort>>8), byte(targetPort))
	if _, err := conn.Write(req); err != nil {
		return fmt.Errorf("SOCKS5 CONNECT 发送失败: %v", err)
	}
	// 响应：VER, REP, RSV, ATYP, BND.ADDR, BND.PORT
	hdr := make([]byte, 4)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		return fmt.Errorf("SOCKS5 CONNECT 无响应: %v", err)
	}
	if hdr[0] != 0x05 {
		return fmt.Errorf("SOCKS5 响应版本不对：%d", hdr[0])
	}
	if hdr[1] != 0x00 {
		return fmt.Errorf("SOCKS5 CONNECT 被拒（REP=%d）", hdr[1])
	}
	switch hdr[3] {
	case 0x01: // IPv4
		if _, err := io.CopyN(io.Discard, conn, 4+2); err != nil {
			return fmt.Errorf("SOCKS5 响应读一半: %v", err)
		}
	case 0x03: // 域名
		lb := make([]byte, 1)
		if _, err := io.ReadFull(conn, lb); err != nil {
			return fmt.Errorf("SOCKS5 响应读一半: %v", err)
		}
		if _, err := io.CopyN(io.Discard, conn, int64(lb[0])+2); err != nil {
			return fmt.Errorf("SOCKS5 响应读一半: %v", err)
		}
	case 0x04: // IPv6
		if _, err := io.CopyN(io.Discard, conn, 16+2); err != nil {
			return fmt.Errorf("SOCKS5 响应读一半: %v", err)
		}
	default:
		return fmt.Errorf("SOCKS5 响应地址类型不对：%d", hdr[3])
	}
	return nil
}

// connectUDPToPeer：把一个已监听的 UDP 套接字 connect 到对端。
// 之后 Write 发出的数据源端口就是监听端口（和真 UDP 服务端回包行为一致），
// 且 Read 只收该对端的包。
// 必须这么做的原因：iperf3 的 UDP 套接字是 connect 到服务器的，
// 回包源端口不是中继端口会被内核直接丢掉；另外沙箱拦未连接套接字的
// sendto（WriteToUDP），只能用这条路。
// Windows 上 connect UDP 套接字同样是标准 Winsock 行为。
func connectUDPToPeer(conn *net.UDPConn, addr *net.UDPAddr) error {
	rc, err := conn.SyscallConn()
	if err != nil {
		return fmt.Errorf("拿套接字失败: %v", err)
	}
	var connErr error
	_ = rc.Control(func(fd uintptr) {
		if ip4 := addr.IP.To4(); ip4 != nil {
			sa := &syscall.SockaddrInet4{Port: addr.Port}
			copy(sa.Addr[:], ip4)
			connErr = connectRawUDP(fd, sa)
		} else if ip16 := addr.IP.To16(); ip16 != nil {
			sa := &syscall.SockaddrInet6{Port: addr.Port}
			copy(sa.Addr[:], ip16)
			connErr = connectRawUDP(fd, sa)
		} else {
			connErr = fmt.Errorf("地址不是 IP：%s", addr)
		}
	})
	if connErr != nil {
		return fmt.Errorf("connect UDP 套接字失败: %v", connErr)
	}
	return nil
}
// 返回本机监听地址（如 127.0.0.1:54321）与关闭函数。
func startSOCKSRelay(viaAddr, targetHost string, targetPort int) (string, func(), error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return "", nil, fmt.Errorf("起 TCP 中继监听失败: %v", err)
	}
	return serveSOCKSRelay(ln, viaAddr, targetHost, targetPort), func() { ln.Close() }, nil
}

// serveSOCKSRelay：在已绑好的 TCP 监听上跑 SOCKS5 中继，返回监听地址。
func serveSOCKSRelay(ln net.Listener, viaAddr, targetHost string, targetPort int) string {
	go func() {
		for {
			client, err := ln.Accept()
			if err != nil {
				return
			}
			go func(client net.Conn) {
				defer client.Close()
				upstream, err := socks5DialTCP(viaAddr, targetHost, targetPort)
				if err != nil {
					logger.Printf("SOCKS 中继：向上游拨号失败: %v", err)
					return
				}
				defer upstream.Close()
				_ = client.SetDeadline(time.Now().Add(socksRelayIdle))
				_ = upstream.SetDeadline(time.Now().Add(socksRelayIdle))
				doneCh := make(chan struct{}, 2)
				go func() { _, _ = io.Copy(upstream, client); doneCh <- struct{}{} }()
				go func() { _, _ = io.Copy(client, upstream); doneCh <- struct{}{} }()
				<-doneCh
			}(client)
		}
	}()
	return ln.Addr().String()
}

// socks5UDPAssociate：经 SOCKS5 建 UDP ASSOCIATE，返回中继 UDP 地址与
// 一条已握手好的 TCP 控制连接（控制连接断了中继就失效，调用方持有它）。
func socks5UDPAssociate(viaAddr string) (relayAddr string, ctrl net.Conn, err error) {
	conn, err := net.DialTimeout("tcp", viaAddr, socksConnectTimeout)
	if err != nil {
		return "", nil, fmt.Errorf("连不上本地 SOCKS5（%s）: %v", viaAddr, err)
	}
	_ = conn.SetDeadline(time.Now().Add(socksConnectTimeout))
	defer conn.SetDeadline(time.Time{})
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		conn.Close()
		return "", nil, fmt.Errorf("SOCKS5 握手发送失败: %v", err)
	}
	resp := make([]byte, 2)
	if _, err := io.ReadFull(conn, resp); err != nil {
		conn.Close()
		return "", nil, fmt.Errorf("SOCKS5 握手无响应: %v", err)
	}
	if resp[0] != 0x05 || resp[1] != 0x00 {
		conn.Close()
		return "", nil, fmt.Errorf("SOCKS5 握手被拒（VER=%d METHOD=%d）", resp[0], resp[1])
	}
	// UDP ASSOCIATE：CMD=3，目标地址填 0.0.0.0:0（让服务器端定）。
	if _, err := conn.Write([]byte{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0}); err != nil {
		conn.Close()
		return "", nil, fmt.Errorf("SOCKS5 UDP ASSOCIATE 发送失败: %v", err)
	}
	hdr := make([]byte, 4)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		conn.Close()
		return "", nil, fmt.Errorf("SOCKS5 UDP ASSOCIATE 无响应: %v", err)
	}
	if hdr[0] != 0x05 || hdr[1] != 0x00 {
		conn.Close()
		return "", nil, fmt.Errorf("SOCKS5 UDP ASSOCIATE 被拒（REP=%d）", hdr[1])
	}
	var ip net.IP
	var port int
	switch hdr[3] {
	case 0x01:
		b := make([]byte, 6)
		if _, err := io.ReadFull(conn, b); err != nil {
			conn.Close()
			return "", nil, fmt.Errorf("SOCKS5 中继地址读一半: %v", err)
		}
		ip = net.IP(b[:4])
		port = int(binary.BigEndian.Uint16(b[4:6]))
	case 0x03:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(conn, lb); err != nil {
			conn.Close()
			return "", nil, fmt.Errorf("SOCKS5 中继地址读一半: %v", err)
		}
		b := make([]byte, int(lb[0])+2)
		if _, err := io.ReadFull(conn, b); err != nil {
			conn.Close()
			return "", nil, fmt.Errorf("SOCKS5 中继地址读一半: %v", err)
		}
		ips, err := net.DefaultResolver.LookupIPAddr(nil, string(b[:len(b)-2]))
		if err != nil || len(ips) == 0 {
			conn.Close()
			return "", nil, fmt.Errorf("SOCKS5 中继地址解析失败: %v", err)
		}
		ip = ips[0].IP
		port = int(binary.BigEndian.Uint16(b[len(b)-2:]))
	case 0x04:
		b := make([]byte, 18)
		if _, err := io.ReadFull(conn, b); err != nil {
			conn.Close()
			return "", nil, fmt.Errorf("SOCKS5 中继地址读一半: %v", err)
		}
		ip = net.IP(b[:16])
		port = int(binary.BigEndian.Uint16(b[16:18]))
	default:
		conn.Close()
		return "", nil, fmt.Errorf("SOCKS5 中继地址类型不对：%d", hdr[3])
	}
	if ip.IsUnspecified() {
		// 有些实现回 0.0.0.0：中继就在 SOCKS 服务器本机上。
		host, _, _ := net.SplitHostPort(viaAddr)
		ip = net.ParseIP(host)
	}
	return fmt.Sprintf("%s:%d", ip.String(), port), conn, nil
}

// socksUDPHeader：给 UDP 数据包包一层 SOCKS5 UDP 头（发向中继时用）。
func socksUDPHeader(targetHost string, targetPort int, payload []byte) []byte {
	host := []byte(targetHost)
	out := make([]byte, 0, 7+len(host)+len(payload))
	out = append(out, 0x00, 0x00, 0x00, 0x03, byte(len(host)))
	out = append(out, host...)
	out = append(out, byte(targetPort>>8), byte(targetPort))
	out = append(out, payload...)
	return out
}

// parseSocksUDPHeader：解析 SOCKS5 UDP 包头，返回目标地址与净荷。
func parseSocksUDPHeader(pkt []byte) (host string, port int, payload []byte, err error) {
	if len(pkt) < 4 || pkt[0] != 0x00 || pkt[1] != 0x00 || pkt[2] != 0x00 {
		return "", 0, nil, fmt.Errorf("UDP 包不是 SOCKS5 格式")
	}
	switch pkt[3] {
	case 0x01:
		if len(pkt) < 10 {
			return "", 0, nil, fmt.Errorf("UDP 包太短")
		}
		return net.IP(pkt[4:8]).String(), int(binary.BigEndian.Uint16(pkt[8:10])), pkt[10:], nil
	case 0x03:
		if len(pkt) < 5 {
			return "", 0, nil, fmt.Errorf("UDP 包太短")
		}
		l := int(pkt[4])
		if len(pkt) < 5+l+2 {
			return "", 0, nil, fmt.Errorf("UDP 包太短")
		}
		return string(pkt[5 : 5+l]), int(binary.BigEndian.Uint16(pkt[5+l : 5+l+2])), pkt[5+l+2:], nil
	case 0x04:
		if len(pkt) < 22 {
			return "", 0, nil, fmt.Errorf("UDP 包太短")
		}
		return net.IP(pkt[4:20]).String(), int(binary.BigEndian.Uint16(pkt[20:22])), pkt[22:], nil
	default:
		return "", 0, nil, fmt.Errorf("UDP 包地址类型不对：%d", pkt[3])
	}
}

// stripSocksUDPHeader：去掉回包的 SOCKS5 UDP 头，返回净荷。
func stripSocksUDPHeader(pkt []byte) ([]byte, error) {
	_, _, payload, err := parseSocksUDPHeader(pkt)
	return payload, err
}

// startSOCKSUDPRelay：起一个本机 UDP 监听，把收到的包经 SOCKS5 UDP ASSOCIATE
// 转到目标（targetHost:targetPort），回包原路返回。
// 返回本机监听地址与关闭函数。iperf3 的 UDP 客户端连这个地址即可。
func startSOCKSUDPRelay(viaAddr, targetHost string, targetPort int) (string, func(), error) {
	local, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		return "", nil, fmt.Errorf("起 UDP 中继监听失败: %v", err)
	}
	closeFn, err := serveSOCKSUDPRelay(local, viaAddr, targetHost, targetPort)
	if err != nil {
		local.Close()
		return "", nil, err
	}
	return local.LocalAddr().String(), closeFn, nil
}

// serveSOCKSUDPRelay：在已绑好的 UDP 连接上跑 SOCKS5 UDP 中继。
// 返回关闭函数。调用方负责在失败时关 local。
func serveSOCKSUDPRelay(local *net.UDPConn, viaAddr, targetHost string, targetPort int) (func(), error) {
	relayAddr, ctrl, err := socks5UDPAssociate(viaAddr)
	if err != nil {
		return nil, err
	}
	relayUDP, err := net.ResolveUDPAddr("udp", relayAddr)
	if err != nil {
		ctrl.Close()
		return nil, fmt.Errorf("SOCKS5 中继 UDP 地址解析失败: %v", err)
	}
	upstream, err := net.DialUDP("udp", nil, relayUDP)
	if err != nil {
		ctrl.Close()
		return nil, fmt.Errorf("拨 SOCKS5 中继 UDP 失败: %v", err)
	}
	var once sync.Once
	var clientAddr *net.UDPAddr
	var mu sync.Mutex
	closeFn := func() {
		once.Do(func() {
			local.Close()
			upstream.Close()
			ctrl.Close()
		})
	}
	go func() {
		buf := make([]byte, 65535)
		for {
			n, addr, err := local.ReadFromUDP(buf)
			if err != nil {
				return
			}
			mu.Lock()
			if clientAddr == nil {
				clientAddr = addr
				// 回包必须从中继监听端口出（iperf3 的 UDP 套接字是 connect
				// 到中继地址的，源端口不对会被内核丢掉）；把监听套接字
				// connect 到客户端，之后 Write 就从监听端口发。
				if err := connectUDPToPeer(local, addr); err != nil {
					logger.Printf("SOCKS UDP 中继：connect 到客户端失败: %v", err)
				}
			}
			mu.Unlock()
			pkt := socksUDPHeader(targetHost, targetPort, buf[:n])
			_ = upstream.SetWriteDeadline(time.Now().Add(socksRelayIdle))
			if _, err := upstream.Write(pkt); err != nil {
				return
			}
		}
	}()
	go func() {
		buf := make([]byte, 65535)
		for {
			n, err := upstream.Read(buf)
			if err != nil {
				return
			}
			payload, err := stripSocksUDPHeader(buf[:n])
			if err != nil {
				continue
			}
			mu.Lock()
			connected := clientAddr != nil
			mu.Unlock()
			if !connected {
				continue
			}
			_ = local.SetWriteDeadline(time.Now().Add(socksRelayIdle))
			_, _ = local.Write(payload)
		}
	}()
	return closeFn, nil
}
