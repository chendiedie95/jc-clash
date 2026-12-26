//go:build windows

package main

import (
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"sync/atomic"
	"syscall"
	"unsafe"

	"github.com/go-ole/go-ole"
	"golang.org/x/sys/windows"
)

// jumplist_windows.go：任务栏跳转列表的 COM 实现（v2.3.5）。
//
// 走 ICustomDestinationList（ShObjIdl.h）：CoCreateInstance 拿到
// DestinationList → SetAppID → BeginList → AddUserTasks（三个 IShellLink）
// → CommitList。GUID 与虚表顺序按 Windows SDK / Chromium 的 jumplist.cc
// 核对过（CLSID_DestinationList {77F10CF0-3DB5-4966-B520-B7C54FD35ED6}，
// IID_ICustomDestinationList {6332DEBF-87B5-4670-90C0-5E57B408A49E}，
// IID_IObjectArray {92CA9DCD-5622-4BBA-A805-5E9F541BD8C9}，
// IID_IShellLinkW {000214F9-0000-0000-C000-000000000046}）。
//
// 难点：AddUserTasks 要的是装 IShellLink 的 IObjectArray，系统没有现成的
// 构造器，所以自己实现一个最小的 IObjectArray COM 对象（QueryInterface /
// AddRef / Release / GetCount / GetAt 五个方法，用 syscall.NewCallback 挂
// 虚表）。沙箱无 Windows：这段代码在 Linux 下不编译，COM 实际效果只能在
// 真机上验证（待验）；能跑的逻辑测试（任务表、参数解析、虚表序号常量）
// 在 jumplist_test.go 里覆盖。
//
// 线程注意：COM 用 STA（COINIT_APARTMENTTHREADED），整个操作锁在一个 OS
// 线程上跑（runtime.LockOSThread），中途不许换线程。

func jumpListAvailable() bool { return true }

var (
	iidCustomDestinationList = ole.NewGUID("{6332DEBF-87B5-4670-90C0-5E57B408A49E}")
	clsidDestinationList     = ole.NewGUID("{77F10CF0-3DB5-4966-B520-B7C54FD35ED6}")
	iidObjectArray           = ole.NewGUID("{92CA9DCD-5622-4BBA-A805-5E9F541BD8C9}")
	iidShellLinkW            = ole.NewGUID("{000214F9-0000-0000-C000-000000000046}")
	clsidShellLink           = ole.NewGUID("{00021401-0000-0000-C000-000000000046}")
)

// ICustomDestinationList / IShellLinkW / IObjectArray 的虚表序号见 jumplist.go
// （共享常量，jumplist_test.go 会核对）。

const (
	hresultSOK     = 0
	hresultNoIface = 0x80004002 // E_NOINTERFACE
	hresultBadArg  = 0x80070057 // E_INVALIDARG
)

// callVtbl：按序号调 COM 对象的虚表方法。第一个参数永远是 this。
func callVtbl(unk *ole.IUnknown, index int, args ...uintptr) uintptr {
	vtbl := (*[32]uintptr)(unsafe.Pointer(unk.RawVTable))
	all := make([]uintptr, 0, len(args)+1)
	all = append(all, uintptr(unsafe.Pointer(unk)))
	all = append(all, args...)
	ret, _, _ := syscall.SyscallN(vtbl[index], all...)
	return ret
}

func hresultErr(hr uintptr, what string) error {
	if hr == hresultSOK {
		return nil
	}
	return fmt.Errorf("%s 失败（HRESULT 0x%08X）", what, uint32(hr))
}

func utf16Ptr(s string) uintptr {
	p, err := syscall.UTF16PtrFromString(s)
	if err != nil {
		return 0
	}
	return uintptr(unsafe.Pointer(p))
}

// ---- 最小 IObjectArray COM 对象 ----
//
// 只实现 AddUserTasks 需要的那部分：GetCount / GetAt。QueryInterface 只认
// IUnknown 与 IObjectArray。对象本身随进程走，不单独释放（跳转列表提交完
// 就没用了，泄漏一个几十字节的结构体可接受）；里面的 IShellLink 由调用方
// 在 CommitList 后统一 Release。

type objectArrayVtbl struct {
	queryInterface uintptr
	addRef         uintptr
	release        uintptr
	getCount       uintptr
	getAt          uintptr
}

type objectArray struct {
	vtbl  *objectArrayVtbl
	refs  int32
	items []*ole.IUnknown // IShellLink 指针（调用方持有所有权）
}

var objectArrayVTable = &objectArrayVtbl{
	queryInterface: syscall.NewCallback(objectArrayQueryInterface),
	addRef:         syscall.NewCallback(objectArrayAddRef),
	release:        syscall.NewCallback(objectArrayRelease),
	getCount:       syscall.NewCallback(objectArrayGetCount),
	getAt:          syscall.NewCallback(objectArrayGetAt),
}

func objectArrayFromItems(items []*ole.IUnknown) *objectArray {
	return &objectArray{vtbl: objectArrayVTable, refs: 1, items: items}
}

func objectArrayQueryInterface(this, riidPtr, ppvPtr uintptr) uintptr {
	riid := (*ole.GUID)(unsafe.Pointer(riidPtr))
	if ole.IsEqualGUID(riid, ole.IID_IUnknown) || ole.IsEqualGUID(riid, iidObjectArray) {
		atomic.AddInt32(&((*objectArray)(unsafe.Pointer(this))).refs, 1)
		*(*uintptr)(unsafe.Pointer(ppvPtr)) = this
		return hresultSOK
	}
	*(*uintptr)(unsafe.Pointer(ppvPtr)) = 0
	return hresultNoIface
}

func objectArrayAddRef(this uintptr) uintptr {
	return uintptr(atomic.AddInt32(&((*objectArray)(unsafe.Pointer(this))).refs, 1))
}

func objectArrayRelease(this uintptr) uintptr {
	return uintptr(atomic.AddInt32(&((*objectArray)(unsafe.Pointer(this))).refs, -1))
}

func objectArrayGetCount(this, countPtr uintptr) uintptr {
	oa := (*objectArray)(unsafe.Pointer(this))
	*(*uint32)(unsafe.Pointer(countPtr)) = uint32(len(oa.items))
	return hresultSOK
}

func objectArrayGetAt(this, index, riidPtr, ppvPtr uintptr) uintptr {
	oa := (*objectArray)(unsafe.Pointer(this))
	if int(index) >= len(oa.items) {
		*(*uintptr)(unsafe.Pointer(ppvPtr)) = 0
		return hresultBadArg
	}
	riid := (*ole.GUID)(unsafe.Pointer(riidPtr))
	if !ole.IsEqualGUID(riid, ole.IID_IUnknown) && !ole.IsEqualGUID(riid, iidShellLinkW) {
		*(*uintptr)(unsafe.Pointer(ppvPtr)) = 0
		return hresultNoIface
	}
	item := oa.items[index]
	item.AddRef()
	*(*uintptr)(unsafe.Pointer(ppvPtr)) = uintptr(unsafe.Pointer(item))
	return hresultSOK
}

// ---- 跳转列表主流程 ----

// applyJumpList：把三项任务写进任务栏跳转列表。只能在 Windows 上跑，
// 必须在 STA 线程里调（内部自己 LockOSThread）。
func applyJumpList() error {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	if err := ole.CoInitializeEx(0, ole.COINIT_APARTMENTTHREADED); err != nil {
		return fmt.Errorf("COM 初始化失败: %v", err)
	}
	defer ole.CoUninitialize()

	// 进程的 AppUserModelID 与跳转列表的 AppID 必须是同一个，
	// 否则任务栏按钮上看不到这份列表。
	appIDPtr, err := syscall.UTF16PtrFromString(jumpListAppID)
	if err != nil {
		return fmt.Errorf("AppID 转码失败: %v", err)
	}
	setAppID := windows.NewLazySystemDLL("shell32.dll").NewProc("SetCurrentProcessExplicitAppUserModelID")
	if hr, _, _ := setAppID.Call(uintptr(unsafe.Pointer(appIDPtr))); hr != 0 {
		return fmt.Errorf("设置进程 AppUserModelID 失败（HRESULT 0x%08X）", uint32(hr))
	}

	exe, err := os.Executable()
	if err != nil {
		return fmt.Errorf("拿不到当前程序路径: %v", err)
	}
	exeDir := filepath.Dir(exe)

	// 三个 IShellLink：目标都是自己，参数区分动作。
	tasks := jumpListTasks()
	links := make([]*ole.IUnknown, 0, len(tasks))
	defer func() {
		for _, l := range links {
			l.Release()
		}
	}()
	for _, t := range tasks {
		link, err := ole.CreateInstance(clsidShellLink, iidShellLinkW)
		if err != nil {
			return fmt.Errorf("创建 ShellLink 失败: %v", err)
		}
		links = append(links, link)
		if hr := callVtbl(link, slSetPath, utf16Ptr(exe)); hresultErr(hr, "ShellLink 设置目标路径") != nil {
			return hresultErr(hr, "ShellLink 设置目标路径")
		}
		if t.Args != "" {
			if hr := callVtbl(link, slSetArguments, utf16Ptr(t.Args)); hresultErr(hr, "ShellLink 设置参数") != nil {
				return hresultErr(hr, "ShellLink 设置参数")
			}
		}
		if hr := callVtbl(link, slSetDescription, utf16Ptr(t.Desc)); hresultErr(hr, "ShellLink 设置说明") != nil {
			return hresultErr(hr, "ShellLink 设置说明")
		}
		if hr := callVtbl(link, slSetWorkingDirectory, utf16Ptr(exeDir)); hresultErr(hr, "ShellLink 设置工作目录") != nil {
			return hresultErr(hr, "ShellLink 设置工作目录")
		}
		if hr := callVtbl(link, slSetIconLocation, utf16Ptr(exe), 0); hresultErr(hr, "ShellLink 设置图标") != nil {
			return hresultErr(hr, "ShellLink 设置图标")
		}
		if hr := callVtbl(link, slSetShowCmd, swShowNormal); hresultErr(hr, "ShellLink 设置显示方式") != nil {
			return hresultErr(hr, "ShellLink 设置显示方式")
		}
	}

	// DestinationList：SetAppID → BeginList → AddUserTasks → CommitList。
	dest, err := ole.CreateInstance(clsidDestinationList, iidCustomDestinationList)
	if err != nil {
		return fmt.Errorf("创建 DestinationList 失败: %v", err)
	}
	defer dest.Release()

	if hr := callVtbl(dest, cdlSetAppID, utf16Ptr(jumpListAppID)); hresultErr(hr, "跳转列表设置 AppID") != nil {
		return hresultErr(hr, "跳转列表设置 AppID")
	}
	var minSlots uint32
	var removed *ole.IUnknown
	if hr := callVtbl(dest, cdlBeginList,
		uintptr(unsafe.Pointer(&minSlots)),
		uintptr(unsafe.Pointer(iidObjectArray)),
		uintptr(unsafe.Pointer(&removed))); hresultErr(hr, "跳转列表开始构建") != nil {
		return hresultErr(hr, "跳转列表开始构建")
	}
	if removed != nil {
		removed.Release()
	}
	arr := objectArrayFromItems(links)
	if hr := callVtbl(dest, cdlAddUserTasks, uintptr(unsafe.Pointer(arr))); hresultErr(hr, "跳转列表添加任务") != nil {
		return hresultErr(hr, "跳转列表添加任务")
	}
	if hr := callVtbl(dest, cdlCommitList); hresultErr(hr, "跳转列表提交") != nil {
		return hresultErr(hr, "跳转列表提交")
	}
	logger.Printf("任务栏跳转列表已设置（%d 项任务）", len(tasks))
	return nil
}
