// SPDX-License-Identifier: EPL-1.0
// The installer and the small uninstaller reuse the launcher's exact extraction,
// download, version inventory and shell ownership checks. No embedded runtime.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

internal static class SetupEntry {
    [STAThread]
    public static int Main(string[] args) {
        return Portable.SetupMain(args);
    }
}

internal static partial class Portable {
    const string ProductId = "FolioDesk.UserInstall.v1";
    const string Receipt = ".foliodesk-files.sha256";
    const string RuntimeDir = "runtime-1.1.27";
    const string RemovalExe = "Uninstall.exe";
    const string BaseExe = "FolioDesk.exe";
    const string Sources = "installer-source";
    const string AppKey = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\FolioDesk";
    static readonly StringComparer CI = StringComparer.OrdinalIgnoreCase;
    static readonly Encoding Utf8Plain = new UTF8Encoding(false, true);
    static string installHome, registration, desktopFolder, menuFolder;
    static bool sandbox = false;
    static Action beforeCommit = delegate {};
    static string ProgramPath { get { return Join(installHome, BaseExe); } }
    static string Self { get { return Assembly.GetExecutingAssembly().Location; } }
    static string RemovalPath { get { return Join(installHome, RemovalExe); } }
    static string Ledger { get { return Join(installHome, Receipt); } }

    static string Personal(Environment.SpecialFolder folder) {
        string p = Environment.GetFolderPath(folder, Environment.SpecialFolderOption.DoNotVerify);
        Check(!String.IsNullOrEmpty(p) && Path.IsPathRooted(p), "没有找到 Windows 用户目录。");
        return Path.GetFullPath(p);
    }

    static void SetTarget() {
        installHome = Join(Personal(Environment.SpecialFolder.LocalApplicationData), "Programs", "FolioDesk");
        registration = AppKey;
        desktopFolder = Personal(Environment.SpecialFolder.DesktopDirectory);
        menuFolder = Personal(Environment.SpecialFolder.Programs);
        SetRoot(installHome);
    }

    static void SetRoot(string home) {
        root = home;
        here = home;
        data = Join(home, "data");
        engine = Join(home, RuntimeDir);
    }

    static void PlainDirectory(string path) {
        Check(Directory.Exists(path) && (File.GetAttributes(path) & FileAttributes.ReparsePoint) == 0,
            "安装路径包含链接或不可用，已保留原文件。");
    }

    static void RequireTarget() {
        Check(Environment.Is64BitOperatingSystem && Environment.Is64BitProcess, "需要 Windows x64。");
        string parent = Path.GetDirectoryName(installHome);
        Check(!installHome.StartsWith(@"\\") && !installHome.Contains(";") &&
              CI.Equals(Path.GetFullPath(installHome), installHome) &&
              CI.Equals(Path.GetFileName(installHome), "FolioDesk"), "请使用本地 Windows 用户目录。");
        Directory.CreateDirectory(parent);
        PlainDirectory(parent);
        if (Directory.Exists(installHome)) PlainDirectory(installHome);
        Check(!File.Exists(installHome), "目标位置已有同名文件。");
    }

    static string NewStage(string parent) {
        string path = Join(parent, ".fd-" + Guid.NewGuid().ToString("N"));
        Check(!Directory.Exists(path) && !File.Exists(path), "临时目录冲突。");
        Directory.CreateDirectory(path);
        PlainDirectory(path);
        return path;
    }

    // Only private scratch folders can be cleaned recursively. Never follow links.
    static void Discard(string parent, string path) {
        try {
            var dir = new DirectoryInfo(path);
            if (!dir.Exists || !CI.Equals(dir.Parent.FullName.TrimEnd('\\'), Path.GetFullPath(parent).TrimEnd('\\')) ||
                !Regex.IsMatch(dir.Name, @"\A\.fd-[a-f0-9]{32}\z")) return;
            CleanStage(dir);
        } catch (IOException) {} catch (UnauthorizedAccessException) {}
    }

    static void CleanStage(DirectoryInfo folder) {
        PlainDirectory(folder.FullName);
        foreach (var f in folder.GetFileSystemInfos()) {
            if ((f.Attributes & FileAttributes.ReparsePoint) != 0) return;
            if (f is DirectoryInfo) CleanStage((DirectoryInfo)f);
            else f.Delete();
        }
        folder.Delete(false);
    }

    // Receipts are scoped to our own program payload, never data, versions,
    // a user's loose files, drive-qualified names or archive-provided paths.
    static string Member(string home, string key) {
        Check(key.Length > 0 && key.Length <= 238 && key.IndexOf('\\') < 0, "清单路径无效。");
        string[] parts = key.Split('/');
        Check(parts.Length == 1
            ? Array.IndexOf(new string[]{BaseExe, RemovalExe, "LICENSE", "README.md", "START.txt",
                "THIRD_PARTY.md", "VERSION", "MANIFEST.sha256", "FolioDesk.ico"}, key) >= 0
            : parts[0] == RuntimeDir || parts[0] == "app" || parts[0] == "source" || parts[0] == Sources,
            "清单包含非程序文件。");
        string path = home;
        PlainDirectory(home);
        foreach (string part in parts) {
            Check(part.Length > 0 && !part.EndsWith(".") && !part.EndsWith(" ") &&
                part.IndexOfAny(Path.GetInvalidFileNameChars()) < 0, "清单文件名无效。");
            path = Join(path, part);
            if (Directory.Exists(path) || File.Exists(path)) {
                Check((File.GetAttributes(path) & FileAttributes.ReparsePoint) == 0, "遇到链接，已停止以保护原文件。");
            }
        }
        path = Path.GetFullPath(path);
        Check(path.StartsWith(home + "\\", StringComparison.OrdinalIgnoreCase), "清单路径超出安装目录。");
        return path;
    }

    static void RecordTree(string home, string folder, SortedDictionary<string,string> files) {
        PlainDirectory(folder);
        foreach (string entry in Directory.EnumerateFileSystemEntries(folder)) {
            string key = entry.Substring(home.Length + 1).Replace('\\','/');
            if (Directory.Exists(entry)) {
                if (key == "data") continue;
                RecordTree(home, entry, files);
            } else {
                Check(files.Count < 8192, "安装文件数量异常。");
                files.Add(key, Hash(Member(home, key)));
            }
        }
    }

    static string Record(string home, out long bytes, out SortedDictionary<string,string> files) {
        files = new SortedDictionary<string,string>(StringComparer.Ordinal);
        RecordTree(home, home, files);
        var lines = new StringBuilder();
        bytes = 0;
        foreach (var item in files) {
            lines.Append(item.Value).Append("  ").Append(item.Key).Append('\n');
            bytes += new FileInfo(Join(home, item.Key)).Length;
        }
        string output = Join(home, Receipt);
        File.WriteAllText(output, lines.ToString(), Utf8Plain);
        return Hash(output);
    }

    static string OwnedDigest() {
        using (var key = Registry.CurrentUser.OpenSubKey(registration)) {
            if (key == null) return null;
            string sum = key.GetValue("FolioDeskReceipt") as string;
            Check(key.GetValue("FolioDeskOwner") as string == ProductId &&
                CI.Equals(key.GetValue("InstallLocation") as string, installHome) &&
                CI.Equals(key.GetValue("UninstallString") as string, Quote(RemovalPath)) &&
                sum != null && Regex.IsMatch(sum, @"\A[a-f0-9]{64}\z"),
                "同名软件登记不属于此安装包，已保留。");
            return sum;
        }
    }

    static Dictionary<string,string> ReadRecord(string digest) {
        PlainDirectory(installHome);
        CheckPlain(Ledger);
        Check(new FileInfo(Ledger).Length < 4 * MB && Hash(Ledger) == digest, "安装清单已改变，已保留现有文件。");
        var files = new Dictionary<string,string>(CI);
        foreach (string line in File.ReadAllLines(Ledger, Utf8Plain)) {
            Check(Regex.IsMatch(line, @"\A[0-9a-f]{64}  .+\z") && files.Count < 8192, "安装清单格式错误。");
            string key = line.Substring(66);
            Member(installHome, key);
            files.Add(key, line.Substring(0, 64));
        }
        Check(files.ContainsKey(BaseExe) && files.ContainsKey(RemovalExe) &&
            files.ContainsKey("VERSION") && files.ContainsKey(RuntimeDir + "/jre/bin/javaw.exe"),
            "缺少安装记录，未更改原文件。");
        return files;
    }

    static void VerifyExisting(Dictionary<string,string> files) {
        foreach (var f in files) {
            string path = Member(installHome, f.Key);
            Check(File.Exists(path) && Hash(path) == f.Value,
                "已安装文件缺失或被修改。请先从 Windows 设置卸载后重装，索引和设置会保留。");
        }
        Check(Ready(engine), "运行环境不完整。");
        if (Directory.Exists(data)) PlainDirectory(data);
    }

    static bool ExistingPortable() {
        if (sandbox) return false;
        using (var key = Registry.CurrentUser.OpenSubKey(StartupKey)) {
            string cmd = key == null ? null : key.GetValue(StartupName) as string;
            if (cmd != null) {
                Match m = Regex.Match(cmd, "\\A\"([^\"]+\\\\FolioDesk\\.exe)\" --login(-delayed)?\\z", RegexOptions.IgnoreCase);
                if (m.Success && !OurLauncher(m.Groups[1].Value) && File.Exists(m.Groups[1].Value)) return true;
            }
        }
        using (var key = Registry.CurrentUser.OpenSubKey(MenuKey)) {
            string owner = key == null ? null : key.GetValue("FolioDeskOwner") as string;
            if (!String.IsNullOrEmpty(owner) && !CI.Equals(owner,installHome) && File.Exists(Join(owner,BaseExe))) return true;
        }
        return false;
    }

    const string LinkLabel = "FolioDesk · 本地文档搜索";
    static bool Shortcut(string folder, bool remove) {
        string path = Join(folder, "FolioDesk.lnk");
        object shell = null, handle = null;
        string temporary = null;
        try {
            if (remove && !File.Exists(path)) return true;
            Directory.CreateDirectory(folder);
            shell = Activator.CreateInstance(Type.GetTypeFromProgID("WScript.Shell", true));
            dynamic service = shell;
            if (File.Exists(path)) {
                CheckPlain(path);
                handle = service.CreateShortcut(path);
                dynamic saved = handle;
                if (!CI.Equals((string)saved.TargetPath, ProgramPath) || (string)saved.Arguments != "" ||
                    (string)saved.Description != LinkLabel) return false;
                if (remove) File.Delete(path);
                return true;
            }
            if (remove) return true;
            temporary = Join(folder,".FolioDesk-" + Guid.NewGuid().ToString("N") + ".lnk");
            handle = service.CreateShortcut(temporary);
            dynamic link = handle;
            link.TargetPath = ProgramPath;
            link.WorkingDirectory = installHome;
            link.Description = LinkLabel;
            link.IconLocation = Join(installHome, "FolioDesk.ico") + ",0";
            link.Save();
            File.Move(temporary, path);
            temporary = null;
            return true;
        } catch (Exception) { return false; }
        finally {
            if (handle != null && Marshal.IsComObject(handle)) Marshal.FinalReleaseComObject(handle);
            if (shell != null && Marshal.IsComObject(shell)) Marshal.FinalReleaseComObject(shell);
            if (temporary != null && File.Exists(temporary)) {
                try { File.Delete(temporary); } catch (IOException) {} catch (UnauthorizedAccessException) {}
            }
        }
    }

    static bool Links(bool remove) {
        bool menuOk = Shortcut(menuFolder, remove);
        bool desktopOk = Shortcut(desktopFolder, remove);
        return menuOk && desktopOk;
    }

    static void Register(string digest, long bytes) {
        Check(OwnedDigest() == null, "安装登记已变化。");
        using (var key = Registry.CurrentUser.CreateSubKey(registration)) {
            Check(key.ValueCount == 0 && key.SubKeyCount == 0, "检测到现有登记，未覆盖。");
            key.SetValue("FolioDeskOwner", ProductId);
            key.SetValue("InstallLocation", installHome);
            key.SetValue("UninstallString", Quote(RemovalPath));
            key.SetValue("FolioDeskReceipt", digest);
            key.SetValue("DisplayName", "FolioDesk");
            key.SetValue("DisplayVersion", BuildInfo.Version);
            key.SetValue("DisplayIcon", Quote(Join(installHome, "FolioDesk.ico")) + ",0");
            key.SetValue("Publisher", "FolioDesk contributors");
            key.SetValue("URLInfoAbout", "https://github.com/" + Repo);
            key.SetValue("NoModify", 1, RegistryValueKind.DWord);
            key.SetValue("NoRepair", 1, RegistryValueKind.DWord);
            key.SetValue("EstimatedSize", (int)((bytes + 1023) / 1024), RegistryValueKind.DWord);
        }
        Check(OwnedDigest() == digest, "写入卸载信息失败。");
    }

    static void Unregister(string digest) {
        Check(OwnedDigest() == digest, "安装登记已变化。");
        using (var key = Registry.CurrentUser.OpenSubKey(registration, true)) {
            foreach (string name in new string[]{"DisplayIcon","DisplayVersion","Publisher","URLInfoAbout",
                "NoModify","NoRepair","EstimatedSize","InstallLocation","UninstallString","DisplayName",
                "FolioDeskOwner","FolioDeskReceipt"}) key.DeleteValue(name, false);
            if (key.ValueCount != 0 || key.SubKeyCount != 0) return;
        }
        Registry.CurrentUser.DeleteSubKey(registration, false);
    }

    static void EmptyFolder(string path) {
        try {
            if (Directory.Exists(path) && (File.GetAttributes(path) & FileAttributes.ReparsePoint) == 0)
                Directory.Delete(path, false);
        } catch (IOException) {} catch (UnauthorizedAccessException) {}
    }

    static void ClearEmptyFolders(HashSet<string> dirs) {
        var deepest = new List<string>(dirs);
        deepest.Sort(delegate(string a, string b) { return b.Length.CompareTo(a.Length); });
        foreach (string p in deepest) EmptyFolder(p);
    }

#if !REMOVER
    static void Resource(string name, string output) {
        using (var input = Assembly.GetExecutingAssembly().GetManifestResourceStream(name)) {
            Check(input != null, "安装包不完整，请重新下载。");
            using (var file = new FileStream(output, FileMode.CreateNew, FileAccess.Write)) input.CopyTo(file);
        }
    }

    static void Unpack(string stage, string home) {
        string zip = Join(stage, "portable.zip");
        Resource("FolioDesk.zip", zip);
        Check(Hash(zip) == SetupInfo.ZipHash, "程序包校验失败，请从 GitHub Releases 重新下载。");
        Extract(zip, "FolioDesk", home, 48 * MB);
        var inv = new Inventory();
        inv.Scan(home, home, 0);
        Check(inv.Verified(home, "v"+Current), "程序文件清单不匹配。");
        CheckApplication(home);
        File.Delete(zip);
        Resource(RemovalExe, Join(home, RemovalExe));
        Check(Hash(Join(home, RemovalExe)) == SetupInfo.UninstallerHash, "卸载程序校验失败。");
        Resource("FolioDesk.ico", Join(home, "FolioDesk.ico"));
        Directory.CreateDirectory(Join(home, Sources));
        foreach (string file in new string[]{"Setup.cs", "Portable.cs", "installer.ps1", "INSTALLER.md", "VERSION", "LICENSE"})
            Resource("source." + file, Join(home, Sources, file));
    }

    static void PrepareInstall(string stage, string home, string beside) {
        SetRoot(home);
        data = Join(stage, "probe");
        Directory.CreateDirectory(data);
        string offline = Join(beside, EngineName + ".zip");
        if (File.Exists(offline)) {
            progress("正在校验离线运行包…");
            Check(new FileInfo(offline).Length <= 128 * MB && Hash(offline) == EngineHash,
                "旁边的离线运行包不匹配。请移开这个 ZIP 后重试，或使用官方原包。");
            File.Copy(offline, Join(home, EngineName + ".zip"));
        } else progress("正在连接运行环境下载站点…");
        try {
            Prepare();
            string copy = Join(home, EngineName + ".zip");
            if (File.Exists(copy)) File.Delete(copy);
            progress("正在验证搜索、预览和 OCR 组件…");
            RunEngine(true);
        } catch (OperationCanceledException) { throw; }
        catch (Exception e) {
            throw new IOException("未能准备运行环境。请检查网络，或将官方原包 " + EngineName +
                ".zip 放到安装包旁再试。\n\n" + e.Message, e);
        } finally { SetRoot(installHome); }
    }

    static void EmptyOrDataOnly() {
        if (!Directory.Exists(installHome)) return;
        PlainDirectory(installHome);
        foreach (string item in Directory.EnumerateFileSystemEntries(installHome)) {
            Check(CI.Equals(item, Join(installHome,"data")) && Directory.Exists(item),
                "安装目录已有其他文件。为保护原文件，未覆盖该目录。\n" + installHome);
            PlainDirectory(item);
        }
    }

    static void CommitInstall(string home, string digest, long bytes, SortedDictionary<string,string> files) {
        EmptyOrDataOnly();
        bool created = !Directory.Exists(installHome);
        var moved = new HashSet<string>(CI);
        bool placedAll = false;
        try {
            if (created) {
                Directory.Move(home, installHome);
                placedAll = true;
            } else {
                // A previous uninstall may have left data here. Never move or copy it.
                var entries = Directory.GetFileSystemEntries(home);
                foreach (string entry in entries) {
                    string target = Join(installHome, Path.GetFileName(entry));
                    if (Directory.Exists(entry)) Directory.Move(entry, target);
                    else File.Move(entry, target);
                    moved.Add(Path.GetFileName(target));
                }
            }
            Register(digest, bytes);
        } catch {
            // Never pull an exposed directory back into recursive scratch cleanup.
            try {
                using (var key = Registry.CurrentUser.OpenSubKey(registration)) {
                    if (key != null && key.GetValue("FolioDeskReceipt") as string == digest &&
                        key.GetValue("FolioDeskOwner") as string == ProductId) Unregister(digest);
                }
            } catch (Exception) {}
            if (placedAll || moved.Count != 0) {
                try {
                    var parents = new HashSet<string>(CI);
                    foreach (var item in files) {
                        if (!placedAll && !moved.Contains(item.Key.Split('/')[0])) continue;
                        string p = Member(installHome,item.Key);
                        if (!File.Exists(p) || Hash(p) != item.Value) continue;
                        File.Delete(p);
                        for (string up = Path.GetDirectoryName(p); !CI.Equals(up,installHome); up = Path.GetDirectoryName(up))
                            parents.Add(up);
                    }
                    if ((placedAll || moved.Contains(Receipt)) && File.Exists(Ledger)) {
                        CheckPlain(Ledger);
                        if (Hash(Ledger) == digest) File.Delete(Ledger);
                    }
                    ClearEmptyFolders(parents);
                    if (created) EmptyFolder(installHome);
                } catch (IOException) {} catch (UnauthorizedAccessException) {}
            }
            throw;
        }
    }

    static bool Install(string beside) {
        RequireTarget();
        progress("正在检查已有安装…");
        string digest = OwnedDigest();
        if (digest != null) {
            VerifyExisting(ReadRecord(digest));
            Check(File.ReadAllText(Join(installHome, "VERSION")).Trim() == BuildInfo.Version,
                "已有其他版本。请在现有 FolioDesk 的设置中心检查更新，原有索引和设置未变。");
            beforeCommit();
            return Links(false);
        }
        Check(!ExistingPortable(),
            "发现已注册的 FolioDesk 便携版。为避免占用两份空间，本次没有安装。\n请在原程序的设置中心检查更新。");
        EmptyOrDataOnly();
        string parent = Path.GetDirectoryName(installHome);
        Check(new DriveInfo(Path.GetPathRoot(parent)).AvailableFreeSpace > 512 * MB, "首次安装需要至少 512 MiB 可用空间。");
        string stage = NewStage(parent);
        try {
            string home = Join(stage, "files");
            progress("正在校验 FolioDesk " + Current + "…");
            Unpack(stage, home);
            PrepareInstall(stage, home, beside);
            progress("正在登记程序文件…");
            long bytes;
            SortedDictionary<string,string> files;
            digest = Record(home, out bytes, out files);
            beforeCommit();
            CommitInstall(home, digest, bytes, files);
            progress("正在创建开始菜单和桌面快捷方式…");
            return Links(false);
        } finally { SetRoot(installHome); Discard(parent,stage); }
    }

    static void VerifyPayload() {
        string parent = Path.GetTempPath();
        string stage = NewStage(parent);
        try { Unpack(stage, Join(stage, "files")); }
        finally { Discard(parent, stage); }
    }
#endif

#if REMOVER || INSTALL_TEST
    static void CheckNotRunning() {
        foreach (string process in new string[]{"javaw", "java", "FolioDesk"}) {
            foreach (var p in Process.GetProcessesByName(process)) {
                using (p) {
                    string exe;
                    try { exe = p.MainModule.FileName; }
                    catch (System.ComponentModel.Win32Exception) { continue; }
                    catch (InvalidOperationException) { continue; }
                    if (exe.StartsWith(installHome + "\\", StringComparison.OrdinalIgnoreCase))
                        throw new IOException("请先在系统托盘中退出 FolioDesk，再卸载。");
                }
            }
        }
    }


    static bool RemoveUpdates() {
        string versions = Join(installHome, "versions");
        if (!Directory.Exists(versions)) return true;
        PlainDirectory(versions);
        bool complete = true;
        foreach (string top in Directory.GetDirectories(versions)) {
            string tag = Path.GetFileName(top);
            if (!Regex.IsMatch(tag, @"\Av[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}\z")) continue;
            try {
                var inv = new Inventory();
                inv.Scan(top,top,0);
                if (inv.Verified(top,tag)) inv.RemoveFiles(top,tag);
                else complete = false;
            } catch (InvalidDataException) { complete = false; }
              catch (IOException) { complete = false; }
              catch (UnauthorizedAccessException) { complete = false; }
        }
        EmptyFolder(versions);
        return complete && !Directory.Exists(versions);
    }

    static bool RemoveManaged() {
        RequireTarget();
        string digest = OwnedDigest();
        Check(digest != null, "没有匹配的安装登记。");
        var files = ReadRecord(digest);
        CheckNotRunning();
        progress("正在核对已安装文件…");
        var removable = new List<string>();
        var dirs = new HashSet<string>(CI);
        bool complete = true;
        foreach (var item in files) {
            string path = Member(installHome,item.Key);
            if (!File.Exists(path)) continue;
            if ((File.GetAttributes(path) & FileAttributes.ReadOnly) != 0 || Hash(path) != item.Value) {
                complete = false;
                continue;
            }
            using (var test = File.Open(path,FileMode.Open,FileAccess.Read,FileShare.None)) {}
            if (item.Key != RemovalExe) removable.Add(item.Key);
            for (string parent = Path.GetDirectoryName(path); !CI.Equals(parent,installHome); parent = Path.GetDirectoryName(parent)) {
                Check(parent != null && parent.StartsWith(installHome + "\\",StringComparison.OrdinalIgnoreCase), "安装路径无效。");
                dirs.Add(parent);
            }
        }
        Check(File.Exists(RemovalPath) && Hash(RemovalPath) == files[RemovalExe], "卸载程序发生变化。");
        if (Directory.Exists(Join(installHome,"versions"))) PlainDirectory(Join(installHome,"versions"));
        if (!sandbox) {
            int state = StartupStatus();
            if (state == On || state == Delayed)
                Check(ChangeStartup(new string[]{"--startup-set", state.ToString(), "0"}) == 0, "无法移除本程序的登录启动项。");
            int menu = Menu("--menu-disable");
            Check(menu == 0 || menu == 3 || menu == 4, "无法移除目录菜单。");
        }
        Links(true);
        progress("正在移除程序，保留索引和个人设置…");
        if (!RemoveUpdates()) complete = false;
        foreach (string item in removable) {
            string path = Member(installHome, item);
            if (File.Exists(path) && Hash(path) == files[item]) File.Delete(path);
            else complete = false;
        }
        ClearEmptyFolders(dirs);
        Check(OwnedDigest() == digest && Hash(Ledger) == digest &&
            Hash(RemovalPath) == files[RemovalExe], "卸载登记已变化。");
        Unregister(digest);
        File.Delete(RemovalPath);
        File.Delete(Ledger);
        EmptyFolder(installHome);
        if (Directory.Exists(installHome))
            foreach (var remaining in Directory.EnumerateFileSystemEntries(installHome))
                if (!CI.Equals(remaining,Join(installHome,"data"))) complete = false;
        return complete;
    }
#endif

#if REMOVER
    // Run a small second copy from the user's temp directory, outside the
    // managed tree. Its destination is always the fixed per-user install root.
    static int StartRemoval(string[] args) {
        RequireTarget();
        string digest = OwnedDigest();
        Check(digest != null, "找不到对应的安装记录。");
        string expected = ReadRecord(digest)[RemovalExe];
        Check(Hash(Self) == expected, "卸载程序与当前安装记录不匹配。");
        if (args.Length == 0) {
            Check(CI.Equals(Self, RemovalPath), "请从 Windows 设置中的已安装应用启动卸载。");
            if (MessageBox.Show("卸载 FolioDesk？\n\n将删除已核对的程序、运行环境和快捷方式。\n索引、设置和文档会保留。",
                "卸载 FolioDesk",MessageBoxButtons.YesNo, MessageBoxIcon.Question,
                MessageBoxDefaultButton.Button2) != DialogResult.Yes) return 0;
            CheckNotRunning();
            string temp = Join(Path.GetTempPath(), "FolioDesk-Uninstall-" + Guid.NewGuid().ToString("N") + ".exe");
            File.Copy(Self,temp);
            Check(Hash(temp) == expected, "卸载组件校验失败。");
            Launch(temp, "--remove " + Process.GetCurrentProcess().Id, Path.GetTempPath(), false);
            return 0;
        }
        int id = 0;
        Check(args.Length == 2 && args[0] == "--remove" && Int32.TryParse(args[1],out id) && id > 0 &&
            CI.Equals(Path.GetDirectoryName(Self).TrimEnd('\\'), Path.GetTempPath().TrimEnd('\\')) &&
            Regex.IsMatch(Path.GetFileName(Self), @"\AFolioDesk-Uninstall-[a-f0-9]{32}\.exe\z"), "卸载命令无效。");
        try {
            using (var parent = Process.GetProcessById(id))
                Check(parent.WaitForExit(15000), "请稍后重新卸载。");
        } catch (ArgumentException) {}
        return ShowProgress(true,RemoveManaged);
    }
#endif

    static Label Caption(string text, int x, int y, int width, int height, float points, bool bold, Color color) {
        return new Label { Text=text, Left=x, Top=y, Width=width, Height=height, AutoEllipsis=true,
            TextAlign=ContentAlignment.MiddleLeft, ForeColor=color, UseMnemonic=false,
            Font=new Font("Microsoft YaHei UI",points,bold ? FontStyle.Bold : FontStyle.Regular,GraphicsUnit.Point) };
    }

    static int ShowProgress(bool remove, Func<bool> work) {
        Exception error = null;
        bool clean = false;
        using (var box = new Form()) {
            box.Text = remove ? "卸载 FolioDesk" : "安装 FolioDesk";
            box.BackColor = Color.White;
            box.Font = new Font("Microsoft YaHei UI", 9);
            box.FormBorderStyle = FormBorderStyle.FixedSingle;
            box.StartPosition = FormStartPosition.CenterScreen;
            box.ClientSize = new Size(480, 202);
            box.ControlBox = !remove;
            box.MaximizeBox = false;
            box.MinimizeBox = false;
            bool closable = false, committed = remove;
            int cancel = 0;
#if INSTALL_TEST
            if (sandbox) { box.ShowInTaskbar = false; box.Opacity = 0; }
#endif
            box.AutoScaleDimensions = new SizeF(96,96);
            box.AutoScaleMode = AutoScaleMode.Dpi;
            box.Icon = Icon.ExtractAssociatedIcon(Self);
            var logo = new PictureBox { Left=26, Top=25, Size=new Size(46,46),
                Image=box.Icon.ToBitmap(), SizeMode=PictureBoxSizeMode.Zoom };
            var title = Caption("FolioDesk",86,18,246,36,17,true,Color.FromArgb(22,41,68));
            var subtitle = Caption(remove ? "卸载程序" : "本地文档搜索", 88,52,244,24,9,false,Color.FromArgb(77,98,126));
            var version = Caption(Current + "   ·   x64",325,29,127,30,9,false,Color.FromArgb(77,98,126));
            version.TextAlign = ContentAlignment.MiddleRight;
            var status = Caption("正在准备…",26,91,428,27,10,false,Color.FromArgb(22,41,68));
            var bar = new ProgressBar { Left=28, Top=128, Width=424, Height=8,
                Style=ProgressBarStyle.Marquee, MarqueeAnimationSpeed=28 };
            var note = Caption(remove ? "保留个人设置、文档和索引" : "仅为当前用户安装  ·  首次准备运行环境约 117 MiB",
                               26,151,430,27,9,false,Color.FromArgb(77,98,126));
            box.Controls.AddRange(new Control[]{logo,title,subtitle,version,status,bar,note});
            box.FormClosing += delegate(object sender, FormClosingEventArgs ev) {
                if (closable || ev.CloseReason != CloseReason.UserClosing) return;
                ev.Cancel = true;
                if (!committed) {
                    Interlocked.Exchange(ref cancel,1);
                    status.Text = "正在取消，清理临时文件…";
                }
            };
            beforeCommit = delegate {
                box.Invoke(new Action(delegate { committed = true; }));
                if (Volatile.Read(ref cancel) != 0) throw new OperationCanceledException();
            };
            progress = delegate(string s) {
                if (Volatile.Read(ref cancel) != 0) throw new OperationCanceledException();
                box.BeginInvoke(new Action(delegate {
                    if (cancel != 0) return;
                    status.Text = s;
                    var m = Regex.Match(s, @"(\d+) / 117 MB");
                    if (m.Success) {
                        bar.Style = ProgressBarStyle.Continuous;
                        bar.Value = Math.Min(99, Int32.Parse(m.Groups[1].Value) * 100 / 117);
                    } else bar.Style = ProgressBarStyle.Marquee;
                }));
            };
            box.Shown += delegate {
                var thread = new Thread(new ThreadStart(delegate {
                    try { clean = work(); } catch (Exception ex) { error = ex; }
                    finally { box.BeginInvoke(new Action(delegate { closable=true; box.Close(); })); }
                }));
                thread.SetApartmentState(ApartmentState.STA);
                thread.Start();
            };
            Application.Run(box);
            if (logo.Image != null) logo.Image.Dispose();
            beforeCommit = delegate {};
            progress = delegate(string ignored) {};
            if (cancel != 0 || error is OperationCanceledException) return 2;
        }
        if (error != null) throw error;
#if INSTALL_TEST
        if (sandbox) return clean ? 0 : 1;
#endif
        if (remove) {
            MessageBox.Show("已卸载 FolioDesk，保留了原有设置和索引。" +
                (!clean ? "\n修改过或无法确认的文件已保留。" : "") +
                (Directory.Exists(installHome) ? "\n" + installHome : ""), "FolioDesk", MessageBoxButtons.OK,MessageBoxIcon.Information);
        } else {
            if (!clean) MessageBox.Show("程序已安装。部分快捷方式无法创建，已有快捷方式未被覆盖。\n" + ProgramPath,"FolioDesk");
            Launch(ProgramPath, "--show", installHome, false);
        }
        return 0;
    }

    internal static int SetupMain(string[] args) {
        bool verify = args.Length == 1 && args[0] == "--verify-payload";
        try {
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
#if !REMOVER
            if (verify) { VerifyPayload(); return 0; }
            Check(args.Length == 0, "不支持的安装命令。");
#endif
            Application.EnableVisualStyles();
            SetTarget();
#if REMOVER
            // The first process exits before the second acquires the mutex.
            if (args.Length == 0) return StartRemoval(args);
#endif
            bool owns;
            using (var mutex = new Mutex(true, @"Local\FolioDesk-UserSetup-v1", out owns)) {
                Check(owns, "FolioDesk 安装程序已在运行。");
                try {
#if REMOVER
                    return StartRemoval(args);
#else
                    return ShowProgress(false,delegate { return Install(Path.GetDirectoryName(Self)); });
#endif
                } finally { mutex.ReleaseMutex(); }
            }
        } catch (Exception e) {
            string message = e is PathTooLongException ? "Windows 用户目录路径过长。请尝试便携版。" : e.Message;
            if (verify) Console.Error.WriteLine(message);
            else MessageBox.Show(message, "FolioDesk", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 1;
        }
    }
}
