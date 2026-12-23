// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

// Embedded Tailscale (tsnet) C-ABI bridge for Blizko on Android.
// Runs a userspace Tailscale node (gVisor netstack + WireGuard, no VpnService)
// and exposes TCP dialing, UDP packet sockets bound to exact ports, status/peer
// snapshots, and Android network-interface updates to JNI.
package main

/*
#include <stdint.h>
#include <stdlib.h>
*/
import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unsafe"

	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

func main() {}

func init() {
	initAndroidEnvironment()
}

// ============================================================================
// Android Network Interfaces (fed from ConnectivityManager / NetworkInterface)
// ============================================================================

type androidIfaceJSON struct {
	Name  string   `json:"name"`
	Index int      `json:"index"`
	MTU   int      `json:"mtu"`
	Flags uint     `json:"flags"`
	Addrs []string `json:"addrs"`
}

var androidIfaces atomic.Value // stores []netmon.Interface

func parseAndroidInterfaces(raw string) ([]netmon.Interface, error) {
	if strings.TrimSpace(raw) == "" {
		return nil, nil
	}
	var parsed []androidIfaceJSON
	if err := json.Unmarshal([]byte(raw), &parsed); err != nil {
		return nil, err
	}
	out := make([]netmon.Interface, 0, len(parsed))
	for _, item := range parsed {
		if item.Name == "" {
			continue
		}
		var altAddrs []net.Addr
		for _, cidr := range item.Addrs {
			ip, ipNet, err := net.ParseCIDR(cidr)
			if err != nil {
				continue
			}
			altAddrs = append(altAddrs, &net.IPNet{
				IP:   ip,
				Mask: ipNet.Mask,
			})
		}
		iface := net.Interface{
			Index: item.Index,
			MTU:   item.MTU,
			Name:  item.Name,
			Flags: net.Flags(item.Flags),
		}
		out = append(out, netmon.Interface{
			Interface: &iface,
			AltAddrs:  altAddrs,
		})
	}
	return out, nil
}

// androidGetInterfaces serves Tailscale's netmon on Android API 30+, where SELinux
// blocks Go's net.Interfaces() RTM_GETLINK netlink call.
func androidGetInterfaces() ([]netmon.Interface, error) {
	if v := androidIfaces.Load(); v != nil {
		if list, ok := v.([]netmon.Interface); ok && len(list) > 0 {
			return list, nil
		}
	}
	// Fallback before Java pushes ConnectivityManager interfaces: ask the kernel
	// for the outbound route to a public IP (no packets sent) so magicsock can boot.
	var addrs []net.Addr
	if c, err := net.Dial("udp4", "1.1.1.1:80"); err == nil {
		if ua, ok := c.LocalAddr().(*net.UDPAddr); ok && ua.IP != nil {
			addrs = append(addrs, &net.IPNet{IP: ua.IP, Mask: net.CIDRMask(24, 32)})
		}
		_ = c.Close()
	}
	if len(addrs) == 0 {
		return []netmon.Interface{
			{
				Interface: &net.Interface{
					Index: 1,
					MTU:   65536,
					Name:  "lo",
					Flags: net.FlagUp | net.FlagLoopback | net.FlagRunning,
				},
				AltAddrs: []net.Addr{&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)}},
			},
		}, nil
	}
	return []netmon.Interface{
		{
			Interface: &net.Interface{
				Index: 2,
				MTU:   1500,
				Name:  "wlan0",
				Flags: net.FlagUp | net.FlagBroadcast | net.FlagMulticast | net.FlagRunning,
			},
			AltAddrs: addrs,
		},
	}, nil
}

// ============================================================================
// Ring Log Buffer
// ============================================================================

const maxLogLines = 120

type logRing struct {
	mu    sync.Mutex
	lines []string
}

func (r *logRing) addf(format string, args ...any) {
	line := fmt.Sprintf(format, args...)
	line = strings.TrimSpace(line)
	if line == "" {
		return
	}
	stamped := time.Now().Format("15:04:05") + " " + line
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.lines) >= maxLogLines {
		copy(r.lines, r.lines[1:])
		r.lines[len(r.lines)-1] = stamped
	} else {
		r.lines = append(r.lines, stamped)
	}
}

func (r *logRing) dump() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return strings.Join(r.lines, "\n")
}

func (r *logRing) clear() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.lines = nil
}

// ============================================================================
// Server & Socket Handle State
// ============================================================================

type udpHandle struct {
	pc         net.PacketConn
	remoteAddr *net.UDPAddr
}

var (
	stateMu    sync.Mutex
	srv        *tsnet.Server
	srvCancel  context.CancelFunc
	srvGen     uint64
	backendSt  = "Stopped"
	lastErr    = ""
	hasAuthKey = false
	browseURL  = ""
	logs       logRing

	handleMu   sync.Mutex
	nextHandle int64 = 1
	tcpConns         = make(map[int64]net.Conn)
	udpConns         = make(map[int64]*udpHandle)
)

func setErrOut(errOut **C.char, err error) {
	if errOut == nil || err == nil {
		return
	}
	*errOut = C.CString(err.Error())
}

func closeAllSocketsLocked() {
	handleMu.Lock()
	tConns := tcpConns
	uConns := udpConns
	tcpConns = make(map[int64]net.Conn)
	udpConns = make(map[int64]*udpHandle)
	handleMu.Unlock()

	for _, c := range tConns {
		_ = c.Close()
	}
	for _, u := range uConns {
		_ = u.pc.Close()
	}
}

func stopServerLocked() {
	srvGen++
	if srvCancel != nil {
		srvCancel()
		srvCancel = nil
	}
	closeAllSocketsLocked()
	if srv != nil {
		s := srv
		srv = nil
		_ = s.Close()
	}
	backendSt = "Stopped"
	lastErr = ""
	browseURL = ""
	hasAuthKey = false
}

func clearDirContents(dir string) error {
	entries, err := os.ReadDir(dir)
	if err != nil {
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	for _, e := range entries {
		if err := os.RemoveAll(filepath.Join(dir, e.Name())); err != nil {
			return err
		}
	}
	return nil
}

func watchServer(ctx context.Context, s *tsnet.Server, gen uint64, usedAuthKey bool) {
	lc, err := s.LocalClient()
	if err != nil {
		stateMu.Lock()
		if srvGen == gen {
			backendSt = "Error"
			lastErr = err.Error()
		}
		stateMu.Unlock()
		return
	}
	watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
	if err != nil {
		if ctx.Err() != nil {
			return
		}
		stateMu.Lock()
		if srvGen == gen {
			backendSt = "Error"
			lastErr = err.Error()
		}
		stateMu.Unlock()
		return
	}
	defer watcher.Close()

	for {
		n, err := watcher.Next()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			stateMu.Lock()
			if srvGen == gen {
				backendSt = "Error"
				lastErr = err.Error()
			}
			stateMu.Unlock()
			return
		}
		stateMu.Lock()
		if srvGen != gen {
			stateMu.Unlock()
			return
		}
		if n.ErrMessage != nil && *n.ErrMessage != "" {
			lastErr = *n.ErrMessage
			logs.addf("ipn error: %s", *n.ErrMessage)
		}
		if n.BrowseToURL != nil && *n.BrowseToURL != "" {
			browseURL = *n.BrowseToURL
			if usedAuthKey && lastErr == "" {
				lastErr = "Auth Key 无效、已过期或已使用，请检查后重新输入。"
			}
		}
		if n.State != nil {
			st := *n.State
			backendSt = st.String()
			logs.addf("state -> %s", backendSt)
			if st == ipn.Running {
				lastErr = ""
				browseURL = ""
			}
		}
		stateMu.Unlock()
	}
}

// ============================================================================
// Status JSON Snapshot
// ============================================================================

type peerStatusJSON struct {
	ID       string   `json:"id"`
	HostName string   `json:"hostName"`
	DNSName  string   `json:"dnsName"`
	OS       string   `json:"os"`
	IPs      []string `json:"ips"`
	Online   bool     `json:"online"`
	Active   bool     `json:"active"`
	Relay    string   `json:"relay"`
	CurAddr  string   `json:"curAddr"`
}

type statusSnapshotJSON struct {
	State          string           `json:"state"`
	Error          string           `json:"error"`
	SelfIP4        string           `json:"selfIp4"`
	SelfIP6        string           `json:"selfIp6"`
	SelfHostName   string           `json:"selfHostName"`
	SelfDNSName    string           `json:"selfDnsName"`
	TailnetName    string           `json:"tailnetName"`
	MagicDNSSuffix string           `json:"magicDnsSuffix"`
	Health         []string         `json:"health"`
	Peers          []peerStatusJSON `json:"peers"`
}

// ============================================================================
// C-ABI Exports
// ============================================================================

//export tsnet_free_string
func tsnet_free_string(s *C.char) {
	if s != nil {
		C.free(unsafe.Pointer(s))
	}
}

//export tsnet_set_interfaces
func tsnet_set_interfaces(ifacesJSON *C.char, defaultIface *C.char) {
	raw := C.GoString(ifacesJSON)
	def := C.GoString(defaultIface)
	if list, err := parseAndroidInterfaces(raw); err == nil && len(list) > 0 {
		androidIfaces.Store(list)
	}
	updateDefaultRouteInterface(def)

	stateMu.Lock()
	s := srv
	stateMu.Unlock()
	if s != nil && s.Sys() != nil {
		if nm, ok := s.Sys().NetMon.GetOK(); ok && nm != nil {
			nm.InjectEvent()
		}
	}
}

//export tsnet_start
func tsnet_start(
	stateDirC *C.char,
	hostnameC *C.char,
	authKeyC *C.char,
	controlURLC *C.char,
	resetState C.int,
	errOut **C.char,
) C.int {
	stateDir := strings.TrimSpace(C.GoString(stateDirC))
	hostname := strings.TrimSpace(C.GoString(hostnameC))
	authKey := strings.TrimSpace(C.GoString(authKeyC))
	controlURL := strings.TrimSpace(C.GoString(controlURLC))

	if stateDir == "" {
		setErrOut(errOut, errors.New("state directory is required"))
		return -1
	}
	if hostname == "" {
		hostname = "blizko-android"
	}

	stateMu.Lock()
	defer stateMu.Unlock()

	stopServerLocked()
	logs.clear()

	if resetState != 0 {
		if err := clearDirContents(stateDir); err != nil {
			setErrOut(errOut, fmt.Errorf("clear state dir: %w", err))
			return -1
		}
	}
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		setErrOut(errOut, fmt.Errorf("create state dir: %w", err))
		return -1
	}

	// Android app sandboxes do not set HOME, XDG_*, or TMPDIR, and /data/local/tmp is not writable.
	// Point Tailscale's logpolicy and Go's temp/cache lookups inside stateDir so tsnet never panics.
	logsDir := filepath.Join(stateDir, "logs")
	tmpDir := filepath.Join(stateDir, "tmp")
	_ = os.MkdirAll(logsDir, 0o700)
	_ = os.MkdirAll(tmpDir, 0o700)
	_ = os.Setenv("TS_LOGS_DIR", logsDir)
	_ = os.Setenv("XDG_CACHE_HOME", logsDir)
	_ = os.Setenv("XDG_CONFIG_HOME", stateDir)
	_ = os.Setenv("HOME", stateDir)
	_ = os.Setenv("TMPDIR", tmpDir)

	s := &tsnet.Server{
		Dir:        stateDir,
		Hostname:   hostname,
		AuthKey:    authKey,
		ControlURL: controlURL,
		Logf: func(format string, args ...any) {
			logs.addf(format, args...)
		},
		UserLogf: func(format string, args ...any) {
			logs.addf(format, args...)
		},
	}

	if err := s.Start(); err != nil {
		_ = s.Close()
		backendSt = "Error"
		lastErr = err.Error()
		setErrOut(errOut, err)
		return -1
	}

	ctx, cancel := context.WithCancel(context.Background())
	srv = s
	srvCancel = cancel
	srvGen++
	gen := srvGen
	backendSt = "Starting"
	lastErr = ""
	browseURL = ""
	hasAuthKey = authKey != ""

	go watchServer(ctx, s, gen, hasAuthKey)
	return 0
}

//export tsnet_stop
func tsnet_stop() {
	stateMu.Lock()
	defer stateMu.Unlock()
	stopServerLocked()
}

//export tsnet_logout
func tsnet_logout(stateDirC *C.char) C.int {
	stateDir := strings.TrimSpace(C.GoString(stateDirC))

	stateMu.Lock()
	s := srv
	stateMu.Unlock()

	if s != nil {
		if lc, err := s.LocalClient(); err == nil {
			ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
			_ = lc.Logout(ctx)
			cancel()
		}
	}

	stateMu.Lock()
	stopServerLocked()
	logs.clear()
	stateMu.Unlock()

	if stateDir != "" {
		_ = clearDirContents(stateDir)
	}
	return 0
}

//export tsnet_get_status_json
func tsnet_get_status_json() *C.char {
	stateMu.Lock()
	s := srv
	snap := statusSnapshotJSON{
		State: backendSt,
		Error: lastErr,
	}
	stateMu.Unlock()

	if s != nil {
		if ip4, ip6 := s.TailscaleIPs(); ip4.IsValid() || ip6.IsValid() {
			if ip4.IsValid() {
				snap.SelfIP4 = ip4.String()
			}
			if ip6.IsValid() {
				snap.SelfIP6 = ip6.String()
			}
		}
		if lc, err := s.LocalClient(); err == nil {
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			st, err := lc.Status(ctx)
			cancel()
			if err == nil && st != nil {
				if st.BackendState != "" {
					snap.State = st.BackendState
				}
				snap.MagicDNSSuffix = st.MagicDNSSuffix
				if st.CurrentTailnet != nil {
					snap.TailnetName = st.CurrentTailnet.Name
				}
				if len(st.Health) > 0 {
					snap.Health = append([]string(nil), st.Health...)
				}
				if st.Self != nil {
					snap.SelfHostName = st.Self.HostName
					snap.SelfDNSName = strings.TrimSuffix(st.Self.DNSName, ".")
					for _, ip := range st.Self.TailscaleIPs {
						if ip.Is4() && snap.SelfIP4 == "" {
							snap.SelfIP4 = ip.String()
						} else if ip.Is6() && snap.SelfIP6 == "" {
							snap.SelfIP6 = ip.String()
						}
					}
				}
				peers := make([]peerStatusJSON, 0, len(st.Peer))
				for _, p := range st.Peer {
					if p == nil {
						continue
					}
					ips := make([]string, 0, len(p.TailscaleIPs))
					for _, ip := range p.TailscaleIPs {
						ips = append(ips, ip.String())
					}
					peers = append(peers, peerStatusJSON{
						ID:       string(p.ID),
						HostName: p.HostName,
						DNSName:  strings.TrimSuffix(p.DNSName, "."),
						OS:       p.OS,
						IPs:      ips,
						Online:   p.Online,
						Active:   p.Active,
						Relay:    p.Relay,
						CurAddr:  p.CurAddr,
					})
				}
				sort.Slice(peers, func(i, j int) bool {
					if peers[i].Online != peers[j].Online {
						return peers[i].Online
					}
					return strings.ToLower(peers[i].HostName) < strings.ToLower(peers[j].HostName)
				})
				snap.Peers = peers
			}
		}
	}

	if snap.State == "Running" && snap.Error != "" {
		snap.Error = ""
	}
	encoded, err := json.Marshal(snap)
	if err != nil {
		return C.CString(`{"state":"Error","error":"failed to encode status"}`)
	}
	return C.CString(string(encoded))
}

//export tsnet_get_logs
func tsnet_get_logs() *C.char {
	return C.CString(logs.dump())
}

// ============================================================================
// TCP Transport
// ============================================================================

//export tsnet_tcp_dial
func tsnet_tcp_dial(
	hostC *C.char,
	port C.int,
	timeoutMs C.int,
	resolvedIPOut *C.char,
	resolvedIPCap C.int,
	errOut **C.char,
) C.int64_t {
	stateMu.Lock()
	s := srv
	stateMu.Unlock()
	if s == nil {
		setErrOut(errOut, errors.New("Tailscale 未启动"))
		return -1
	}

	host := strings.TrimSpace(C.GoString(hostC))
	if host == "" {
		setErrOut(errOut, errors.New("主机地址为空"))
		return -1
	}
	dur := time.Duration(timeoutMs) * time.Millisecond
	if dur <= 0 {
		dur = 25 * time.Second
	}

	ctx, cancel := context.WithTimeout(context.Background(), dur)
	defer cancel()

	addr := net.JoinHostPort(host, strconv.Itoa(int(port)))
	conn, err := s.Dial(ctx, "tcp", addr)
	if err != nil {
		setErrOut(errOut, err)
		return -1
	}

	if resolvedIPOut != nil && resolvedIPCap > 1 {
		var ipStr string
		if ta, ok := conn.RemoteAddr().(*net.TCPAddr); ok && ta.IP != nil {
			ipStr = ta.IP.String()
		} else if h, _, splitErr := net.SplitHostPort(conn.RemoteAddr().String()); splitErr == nil {
			ipStr = h
		}
		if ipStr != "" {
			dst := unsafe.Slice((*byte)(unsafe.Pointer(resolvedIPOut)), int(resolvedIPCap))
			n := copy(dst[:len(dst)-1], ipStr)
			dst[n] = 0
		}
	}

	handleMu.Lock()
	h := nextHandle
	nextHandle++
	tcpConns[h] = conn
	handleMu.Unlock()
	return C.int64_t(h)
}

//export tsnet_tcp_read
func tsnet_tcp_read(
	handle C.int64_t,
	buf *C.uint8_t,
	length C.int,
	timeoutMs C.int,
	errOut **C.char,
) C.int {
	if buf == nil || length <= 0 {
		return 0
	}
	handleMu.Lock()
	conn := tcpConns[int64(handle)]
	handleMu.Unlock()
	if conn == nil {
		setErrOut(errOut, errors.New("socket closed"))
		return -1
	}

	if timeoutMs > 0 {
		_ = conn.SetReadDeadline(time.Now().Add(time.Duration(timeoutMs) * time.Millisecond))
	} else {
		_ = conn.SetReadDeadline(time.Time{})
	}

	dst := unsafe.Slice((*byte)(unsafe.Pointer(buf)), int(length))
	n, err := conn.Read(dst)
	if n > 0 {
		return C.int(n)
	}
	if err != nil {
		if errors.Is(err, io.EOF) {
			return 0
		}
		var netErr net.Error
		if errors.As(err, &netErr) && netErr.Timeout() {
			return -2
		}
		setErrOut(errOut, err)
		return -1
	}
	return 0
}

//export tsnet_tcp_write
func tsnet_tcp_write(
	handle C.int64_t,
	buf *C.uint8_t,
	length C.int,
	errOut **C.char,
) C.int {
	if length <= 0 {
		return 0
	}
	if buf == nil {
		setErrOut(errOut, errors.New("null buffer"))
		return -1
	}
	handleMu.Lock()
	conn := tcpConns[int64(handle)]
	handleMu.Unlock()
	if conn == nil {
		setErrOut(errOut, errors.New("socket closed"))
		return -1
	}

	src := unsafe.Slice((*byte)(unsafe.Pointer(buf)), int(length))
	written := 0
	for written < len(src) {
		n, err := conn.Write(src[written:])
		written += n
		if err != nil {
			setErrOut(errOut, err)
			return -1
		}
	}
	return C.int(written)
}

//export tsnet_tcp_close
func tsnet_tcp_close(handle C.int64_t) {
	handleMu.Lock()
	conn := tcpConns[int64(handle)]
	delete(tcpConns, int64(handle))
	handleMu.Unlock()
	if conn != nil {
		_ = conn.Close()
	}
}

// ============================================================================
// UDP Transport (High Performance SRTP/SRTCP bound to exact Tailscale IP:port)
// ============================================================================

//export tsnet_udp_open
func tsnet_udp_open(remoteIPC *C.char, port C.int, errOut **C.char) C.int64_t {
	stateMu.Lock()
	s := srv
	stateMu.Unlock()
	if s == nil {
		setErrOut(errOut, errors.New("Tailscale 未启动"))
		return -1
	}

	remoteAddr, err := netip.ParseAddr(strings.TrimSpace(C.GoString(remoteIPC)))
	if err != nil {
		setErrOut(errOut, fmt.Errorf("invalid remote IP: %w", err))
		return -1
	}
	remoteAddr = remoteAddr.Unmap()

	ip4, ip6 := s.TailscaleIPs()
	var localIP netip.Addr
	var network string
	if remoteAddr.Is4() {
		localIP = ip4
		network = "udp4"
	} else {
		localIP = ip6
		network = "udp6"
	}
	if !localIP.IsValid() {
		setErrOut(errOut, fmt.Errorf("Tailscale 没有可用的 %s 地址", network))
		return -1
	}

	listenAddr := net.JoinHostPort(localIP.String(), strconv.Itoa(int(port)))
	pc, err := s.ListenPacket(network, listenAddr)
	if err != nil {
		setErrOut(errOut, err)
		return -1
	}

	uh := &udpHandle{
		pc: pc,
		remoteAddr: &net.UDPAddr{
			IP:   net.IP(remoteAddr.AsSlice()),
			Port: int(port),
		},
	}

	handleMu.Lock()
	h := nextHandle
	nextHandle++
	udpConns[h] = uh
	handleMu.Unlock()
	return C.int64_t(h)
}

//export tsnet_udp_recv
func tsnet_udp_recv(
	handle C.int64_t,
	buf *C.uint8_t,
	capacity C.int,
	errOut **C.char,
) C.int {
	if buf == nil || capacity <= 0 {
		return -1
	}
	handleMu.Lock()
	uh := udpConns[int64(handle)]
	handleMu.Unlock()
	if uh == nil {
		setErrOut(errOut, errors.New("socket closed"))
		return -1
	}

	dst := unsafe.Slice((*byte)(unsafe.Pointer(buf)), int(capacity))
	for {
		n, from, err := uh.pc.ReadFrom(dst)
		if err != nil {
			setErrOut(errOut, err)
			return -1
		}
		if ua, ok := from.(*net.UDPAddr); ok && ua.IP != nil && !ua.IP.Equal(uh.remoteAddr.IP) {
			continue
		}
		return C.int(n)
	}
}

//export tsnet_udp_send
func tsnet_udp_send(
	handle C.int64_t,
	buf *C.uint8_t,
	length C.int,
	errOut **C.char,
) C.int {
	if length <= 0 {
		return 0
	}
	if buf == nil {
		setErrOut(errOut, errors.New("null buffer"))
		return -1
	}
	handleMu.Lock()
	uh := udpConns[int64(handle)]
	handleMu.Unlock()
	if uh == nil {
		setErrOut(errOut, errors.New("socket closed"))
		return -1
	}

	src := unsafe.Slice((*byte)(unsafe.Pointer(buf)), int(length))
	n, err := uh.pc.WriteTo(src, uh.remoteAddr)
	if err != nil {
		setErrOut(errOut, err)
		return -1
	}
	return C.int(n)
}

//export tsnet_udp_close
func tsnet_udp_close(handle C.int64_t) {
	handleMu.Lock()
	uh := udpConns[int64(handle)]
	delete(udpConns, int64(handle))
	handleMu.Unlock()
	if uh != nil {
		_ = uh.pc.Close()
	}
}
