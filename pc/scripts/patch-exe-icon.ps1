param(
    [Parameter(Mandatory = $true)]
    [string]$ExePath,
    [Parameter(Mandatory = $true)]
    [string]$IcoPath
)

$ErrorActionPreference = 'Stop'

if (!(Test-Path -LiteralPath $ExePath)) {
    throw "実行ファイルが見つかりません: $ExePath"
}
if (!(Test-Path -LiteralPath $IcoPath)) {
    throw "アイコンファイルが見つかりません: $IcoPath"
}

$exeFull = (Resolve-Path -LiteralPath $ExePath).Path
$icoFull = (Resolve-Path -LiteralPath $IcoPath).Path
$icoBytes = [System.IO.File]::ReadAllBytes($icoFull)

if ($icoBytes.Length -lt 6) {
    throw "ICO ファイルのサイズが不正です: $icoFull"
}

$reserved = [BitConverter]::ToUInt16($icoBytes, 0)
$icoType = [BitConverter]::ToUInt16($icoBytes, 2)
$count = [BitConverter]::ToUInt16($icoBytes, 4)
if ($reserved -ne 0 -or $icoType -ne 1 -or $count -eq 0) {
    throw "有効な ICO ヘッダーではありません (reserved=$reserved, type=$icoType, count=$count)"
}
if ($icoBytes.Length -lt (6 + 16 * $count)) {
    throw "ICO ディレクトリが破損しています"
}

Add-Type @"
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;

public class PeIconPatcher {
    public delegate bool EnumResNameProc(IntPtr hModule, IntPtr lpszType, IntPtr lpszName, IntPtr lParam);
    public delegate bool EnumResLangProc(IntPtr hModule, IntPtr lpszType, IntPtr lpszName, ushort wIDLanguage, IntPtr lParam);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr LoadLibraryEx(string lpFileName, IntPtr hFile, uint dwFlags);

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool FreeLibrary(IntPtr hModule);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool EnumResourceNames(IntPtr hModule, IntPtr lpszType, EnumResNameProc lpEnumFunc, IntPtr lParam);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool EnumResourceLanguages(IntPtr hModule, IntPtr lpszType, IntPtr lpszName, EnumResLangProc lpEnumFunc, IntPtr lParam);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr BeginUpdateResource(string pFileName, bool bDeleteExistingResources);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool UpdateResource(IntPtr hUpdate, IntPtr lpType, IntPtr lpName, ushort wLanguage, byte[] lpData, uint cbData);

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool EndUpdateResource(IntPtr hUpdate, bool fDiscard);

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern IntPtr FindResourceEx(IntPtr hModule, IntPtr lpType, IntPtr lpName, ushort wLanguage);

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern IntPtr LoadResource(IntPtr hModule, IntPtr hResInfo);

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern IntPtr LockResource(IntPtr hResData);

    [DllImport("kernel32.dll", SetLastError = true)]
    static extern uint SizeofResource(IntPtr hModule, IntPtr hResInfo);

    struct VersionEntry {
        public IntPtr Name;
        public ushort Lang;
        public byte[] Data;
    }

    // ファイルの情報（RT_VERSION）を読み出す。Windows はタスクバーやピン留めの名前にこの説明・製品名を使う
    static List<VersionEntry> ReadVersionResources(string exePath) {
        var list = new List<VersionEntry>();
        IntPtr hMod = LoadLibraryEx(exePath, IntPtr.Zero, 0x00000002u); // LOAD_LIBRARY_AS_DATAFILE
        if (hMod == IntPtr.Zero) {
            throw new Exception("LoadLibraryEx failed: " + Marshal.GetLastWin32Error());
        }
        try {
            EnumResourceNames(hMod, (IntPtr)16, (hm, t, n, lp) => {
                if ((ulong)n.ToInt64() >= 0x10000) return true; // 名前付きの版情報は扱わない
                EnumResourceLanguages(hm, t, n, (hm2, t2, n2, lang, lp2) => {
                    IntPtr info = FindResourceEx(hm2, t2, n2, lang);
                    if (info == IntPtr.Zero) return true;
                    uint size = SizeofResource(hm2, info);
                    IntPtr ptr = LockResource(LoadResource(hm2, info));
                    if (ptr == IntPtr.Zero || size == 0) return true;
                    byte[] data = new byte[size];
                    Marshal.Copy(ptr, data, 0, (int)size);
                    list.Add(new VersionEntry { Name = n2, Lang = lang, Data = data });
                    return true;
                }, IntPtr.Zero);
                return true;
            }, IntPtr.Zero);
        } finally {
            FreeLibrary(hMod);
        }
        return list;
    }

    // 同じ文字数の UTF-16 文字列だけを置き換える（版情報の構造・長さを変えないため）
    static int ReplaceUtf16(byte[] data, string from, string to) {
        if (from.Length != to.Length) throw new ArgumentException("from と to は同じ文字数にする");
        byte[] f = System.Text.Encoding.Unicode.GetBytes(from);
        byte[] r = System.Text.Encoding.Unicode.GetBytes(to);
        int hits = 0;
        for (int i = 0; i + f.Length <= data.Length; i += 2) {
            bool match = true;
            for (int j = 0; j < f.Length; j++) {
                if (data[i + j] != f[j]) { match = false; break; }
            }
            if (match) {
                Buffer.BlockCopy(r, 0, data, i, r.Length);
                hits++;
                i += f.Length - 2;
            }
        }
        return hits;
    }

    public static byte[] RebrandVersionData(byte[] data) {
        byte[] copy = (byte[])data.Clone();
        ReplaceUtf16(copy, "electron.exe", "LinkFlow.exe");
        ReplaceUtf16(copy, "Electron", "LinkFlow");
        return copy;
    }

    struct ResEntry {
        public int Type;
        public IntPtr Name;
        public string StringName;
        public ushort Lang;
    }

    static List<ResEntry> CollectExistingIconResources(string exePath) {
        var list = new List<ResEntry>();
        IntPtr hMod = LoadLibraryEx(exePath, IntPtr.Zero, 0x00000002u); // LOAD_LIBRARY_AS_DATAFILE
        if (hMod == IntPtr.Zero) {
            throw new Exception("LoadLibraryEx failed: " + Marshal.GetLastWin32Error());
        }
        try {
            foreach (int rtype in new[] { 14, 3 }) { // RT_GROUP_ICON, RT_ICON
                EnumResourceNames(hMod, (IntPtr)rtype, (hm, t, n, lp) => {
                    bool isInt = ((ulong)n.ToInt64() < 0x10000);
                    string strName = isInt ? null : Marshal.PtrToStringUni(n);
                    EnumResourceLanguages(hm, t, n, (hm2, t2, n2, lang, lp2) => {
                        list.Add(new ResEntry {
                            Type = rtype,
                            Name = isInt ? n : IntPtr.Zero,
                            StringName = strName,
                            Lang = lang
                        });
                        return true;
                    }, IntPtr.Zero);
                    return true;
                }, IntPtr.Zero);
            }
        } finally {
            FreeLibrary(hMod);
        }
        return list;
    }

    public static void PatchIcon(string exePath, byte[] icoBytes) {
        int count = BitConverter.ToUInt16(icoBytes, 4);
        Exception lastErr = null;
        for (int attempt = 0; attempt < 8; attempt++) {
            if (attempt > 0) {
                System.Threading.Thread.Sleep(500 * attempt);
            }
            try {
                PatchIconOnce(exePath, icoBytes, count);
                return;
            } catch (Exception ex) {
                lastErr = ex;
            }
        }
        throw lastErr ?? new Exception("PatchIcon failed");
    }

    static void PatchIconOnce(string exePath, byte[] icoBytes, int count) {
        var existing = CollectExistingIconResources(exePath);
        var versions = ReadVersionResources(exePath);

        IntPtr hUpdate = BeginUpdateResource(exePath, false);
        if (hUpdate == IntPtr.Zero) {
            throw new Exception("BeginUpdateResource failed: " + Marshal.GetLastWin32Error());
        }

        bool discard = true;
        try {
            // 既存のアイコン・グループアイコンをすべて削除
            foreach (var item in existing) {
                IntPtr namePtr = item.StringName != null ? Marshal.StringToHGlobalUni(item.StringName) : item.Name;
                try {
                    if (!UpdateResource(hUpdate, (IntPtr)item.Type, namePtr, item.Lang, null, 0)) {
                        throw new Exception("Delete existing icon resource failed: " + Marshal.GetLastWin32Error());
                    }
                } finally {
                    if (item.StringName != null && namePtr != IntPtr.Zero) {
                        Marshal.FreeHGlobal(namePtr);
                    }
                }
            }

            const ushort langId = 1033; // en-US (electron.exe 既定リソースと同一)
            byte[] grpDir = new byte[6 + 14 * count];
            // GRPICONDIR ヘッダー (6 バイト)
            grpDir[0] = 0; grpDir[1] = 0;
            grpDir[2] = 1; grpDir[3] = 0;
            grpDir[4] = (byte)(count & 0xFF);
            grpDir[5] = (byte)((count >> 8) & 0xFF);

            for (int i = 0; i < count; i++) {
                int entryOff = 6 + 16 * i;
                uint imgSize = BitConverter.ToUInt32(icoBytes, entryOff + 8);
                uint imgOffset = BitConverter.ToUInt32(icoBytes, entryOff + 12);
                if (imgOffset + imgSize > (uint)icoBytes.Length) {
                    throw new Exception("ICO 画像データの範囲外参照です (index=" + i + ")");
                }

                byte[] imgData = new byte[imgSize];
                Buffer.BlockCopy(icoBytes, (int)imgOffset, imgData, 0, (int)imgSize);

                int iconId = i + 1;
                if (!UpdateResource(hUpdate, (IntPtr)3, (IntPtr)iconId, langId, imgData, (uint)imgData.Length)) {
                    throw new Exception("UpdateResource(RT_ICON) failed: " + Marshal.GetLastWin32Error());
                }

                // GRPICONDIRENTRY (14 バイト): 先頭 12 バイトは ICONDIRENTRY と同一、末尾 2 バイトが nID
                int grpEntryOff = 6 + 14 * i;
                Buffer.BlockCopy(icoBytes, entryOff, grpDir, grpEntryOff, 12);
                grpDir[grpEntryOff + 12] = (byte)(iconId & 0xFF);
                grpDir[grpEntryOff + 13] = (byte)((iconId >> 8) & 0xFF);
            }

            if (!UpdateResource(hUpdate, (IntPtr)14, (IntPtr)1, langId, grpDir, (uint)grpDir.Length)) {
                throw new Exception("UpdateResource(RT_GROUP_ICON) failed: " + Marshal.GetLastWin32Error());
            }

            // ファイルの説明・製品名を Electron から LinkFlow にする
            foreach (var v in versions) {
                byte[] patched = RebrandVersionData(v.Data);
                if (!UpdateResource(hUpdate, (IntPtr)16, v.Name, v.Lang, patched, (uint)patched.Length)) {
                    throw new Exception("UpdateResource(RT_VERSION) failed: " + Marshal.GetLastWin32Error());
                }
            }

            if (!EndUpdateResource(hUpdate, false)) {
                throw new Exception("EndUpdateResource failed: " + Marshal.GetLastWin32Error());
            }
            discard = false;
        } finally {
            if (discard) {
                EndUpdateResource(hUpdate, true);
            }
        }
    }
}
"@

[PeIconPatcher]::PatchIcon($exeFull, $icoBytes)
Write-Output "Patched PE icon ($count sizes) and version info: $exeFull"
