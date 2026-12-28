// SPDX-License-Identifier: EPL-1.0
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;

// Only FolioDesk code is shipped. The unmodified engine comes from its publisher.
internal static partial class Portable {
    const string Repo = "NNNNNNAAAAAA/FolioDesk";
    const string Api = "https://api.github.com/repos/" + Repo;
    const string EngineName = "DocFetcher-1.1.27-Windows-64bit-Portable";
    const string EngineHash = "ae76d2070f15f34838ca4dcd60b48506e503cc58e7310dcd4cbed07f27f2dc96";
    const string EnginePath = "/project/docfetcher/docfetcher/1.1.27/" + EngineName + ".zip";
    const long MB = 1048576;
    static readonly Version Current = new Version(BuildInfo.Version);
    static string here = Path.GetFullPath(AppDomain.CurrentDomain.BaseDirectory).TrimEnd('\\');
    static string root = here;
    static string data, engine;
    static Action<string> progress = delegate(string s) {};
    static string Join(params string[] args) { return Path.Combine(args); }
    static string Quote(string s) { return "\"" + s + "\""; }

    static void Check(bool ok, string error) {
        if (!ok) throw new InvalidDataException(error);
    }

    static string Hash(string path) {
        using (var stream = File.OpenRead(path))
        using (var sha = SHA256.Create())
            return BitConverter.ToString(sha.ComputeHash(stream)).Replace("-", "").ToLowerInvariant();
    }

    static Version Parse(string tag) {
        Check(tag != null && Regex.IsMatch(tag, @"\Av(0|[1-9]\d{0,4})\.(0|[1-9]\d{0,4})\.(0|[1-9]\d{0,4})\z"),
              "版本号格式无效。");
        return new Version(tag.Substring(1));
    }

    static bool Trusted(Uri uri, bool upstream) {
        if (uri.Scheme != "https" || !uri.IsDefaultPort || uri.UserInfo != "") return false;
        string host = uri.DnsSafeHost.ToLowerInvariant();
        return upstream ? host == "downloads.sourceforge.net" || host.EndsWith(".dl.sourceforge.net", StringComparison.Ordinal)
                        : host == "api.github.com" || host == "github.com" ||
                          host == "release-assets.githubusercontent.com" || host == "objects.githubusercontent.com";
    }

    static void Download(string address, Stream target, long limit, bool upstream) {
        Uri uri = new Uri(address);
        for (int i = 0; i < 7; i++) {
            Check(Trusted(uri, upstream), "拒绝非官方的下载地址。");
            var req = (HttpWebRequest)WebRequest.Create(uri);
            req.AllowAutoRedirect = false;
            req.Timeout = 20000;
            req.ReadWriteTimeout = 40000;
            req.UserAgent = "FolioDesk/" + Current + " (Windows x64)";
            if (uri.Host == "api.github.com") req.Accept = "application/vnd.github+json";
            using (var res = (HttpWebResponse)req.GetResponse()) {
                if ((int)res.StatusCode >= 300 && (int)res.StatusCode < 400) {
                    uri = new Uri(uri, res.Headers["Location"]);
                    continue;
                }
                Check(res.StatusCode == HttpStatusCode.OK && res.ContentLength <= limit, "下载响应异常。");
                long total = 0, last = -1;
                byte[] buf = new byte[65536];
                using (var input = res.GetResponseStream()) {
                    int n;
                    while ((n = input.Read(buf, 0, buf.Length)) > 0) {
                        total += n;
                        Check(total <= limit, "下载超过大小限制。");
                        target.Write(buf, 0, n);
                        if (upstream && last != total / MB) {
                            last = total / MB;
                            progress("首次准备运行环境    " + last + " / 117 MB");
                        }
                    }
                }
                return;
            }
        }
        throw new IOException("下载重定向次数过多。");
    }

    static Dictionary<string,object> Request(string url) {
        using (var stream = new MemoryStream()) {
            Download(url, stream, 2 * MB, false);
            return new JavaScriptSerializer().Deserialize<Dictionary<string,object>>(Encoding.UTF8.GetString(stream.ToArray()));
        }
    }

    static void Extract(string zip, string prefix, string target, long max) {
        string start = Path.GetFullPath(target).TrimEnd('\\') + "\\";
        Directory.CreateDirectory(start);
        long total = 0;
        using (var z = ZipFile.OpenRead(zip)) {
            Check(z.Entries.Count > 0 && z.Entries.Count <= 4096, "压缩包条目数量无效。");
            foreach (var e in z.Entries) {
                string key = e.FullName.Replace('\\','/');
                Check(key.StartsWith(prefix + "/", StringComparison.Ordinal), "压缩包目录结构不符合预期。");
                string rel = key.Substring(prefix.Length + 1);
                if (rel == "") continue;
                foreach (string part in rel.TrimEnd('/').Split('/')) {
                    Check(part.Length > 0 && part.IndexOfAny(Path.GetInvalidFileNameChars()) < 0 &&
                          !part.EndsWith(".") && !part.EndsWith(" ") &&
                          !Regex.IsMatch(part, @"^(con|prn|aux|nul|com\d|lpt\d)(\.|$)", RegexOptions.IgnoreCase),
                          "压缩包包含无效路径。");
                }
                string dest = Path.GetFullPath(Join(start, rel));
                Check(dest.StartsWith(start, StringComparison.OrdinalIgnoreCase), "压缩包路径越界。");
                if (key.EndsWith("/")) continue;
                Directory.CreateDirectory(Path.GetDirectoryName(dest));
                Check(e.Length <= max - total, "解压大小超限。");
                using (var src = e.Open())
                using (var dst = new FileStream(dest, FileMode.CreateNew, FileAccess.Write)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = src.Read(buf, 0, buf.Length)) != 0) {
                        total += n;
                        Check(total <= max, "解压大小超限。");
                        dst.Write(buf, 0, n);
                    }
                }
            }
        }
    }

    static string Scratch() {
        string tmp = Join(root, ".folio-stage-" + Guid.NewGuid().ToString("N"));
        Check(!Directory.Exists(tmp), "临时目录冲突。");
        Directory.CreateDirectory(tmp);
        return tmp;
    }

    static void Cleanup(string path) {
        try {
            var f = new DirectoryInfo(path);
            if (f.Exists && f.Parent.FullName.Equals(root, StringComparison.OrdinalIgnoreCase) &&
                Regex.IsMatch(f.Name, @"^\.folio-stage-[a-f0-9]{32}$") &&
                (f.Attributes & FileAttributes.ReparsePoint) == 0) f.Delete(true);
        } catch (IOException) {} catch (UnauthorizedAccessException) {}
    }

    static bool Ready(string path) {
        return File.Exists(Join(path, "jre", "bin", "javaw.exe")) &&
               File.Exists(Join(path, "misc", "licenses.zip")) &&
               File.Exists(Join(path, "lib", "pdfbox-2.0.35.jar")) &&
               File.Exists(Join(path, "lib", "net.sourceforge.docfetcher-1.1.27-portable_20260119-235832.jar"));
    }

    static void Prepare() {
        if (Ready(engine)) return;
        Check(!Directory.Exists(engine), "运行目录不完整，请将程序重新解压到空目录，保留 data 文件夹。");
        Check(new DriveInfo(Path.GetPathRoot(root)).AvailableFreeSpace > 512 * MB, "首次运行需要至少 512 MB 可用空间。");
        string tmp = Scratch();
        try {
            string zip = Join(root, EngineName + ".zip");
            if (!File.Exists(zip)) {
                zip = Join(tmp, "upstream.zip");
                Exception failure = null;
                foreach (var host in new string[]{"downloads.sourceforge.net","unlimited.dl.sourceforge.net","netix.dl.sourceforge.net"}) {
                    try {
                        using (var dst = File.Create(zip)) Download("https://" + host + EnginePath, dst, 128 * MB, true);
                        Check(Hash(zip) == EngineHash, "官方运行包校验失败。");
                        failure = null;
                        break;
                    } catch (OperationCanceledException) { throw; }
                      catch (Exception e) { failure = e; }
                }
                if (failure != null) throw new IOException("无法获取官方运行包。可将原始 " + EngineName + ".zip 放到启动器旁重试。\n" + failure.Message);
            }
            progress("正在校验并解压官方运行环境…");
            Check(Hash(zip) == EngineHash, "DocFetcher ZIP 校验不符，请重新下载官方原包。");
            string staging = Join(tmp, "engine");
            Extract(zip, EngineName, staging, 512 * MB);
            Check(Ready(staging), "运行环境不完整。");
            Directory.Move(staging, engine);
        } finally { Cleanup(tmp); }
    }

    static string Pointer { get { return Join(data, "active-version"); } }

    static void Activate(string tag) {
        string tmp = Join(data, "active-" + Guid.NewGuid().ToString("N"));
        try {
            File.WriteAllText(tmp, tag, new UTF8Encoding(false));
            if (File.Exists(Pointer)) File.Replace(tmp, Pointer, null);
            else File.Move(tmp, Pointer);
        } finally {
            try { if (File.Exists(tmp)) File.Delete(tmp); }
            catch (IOException) {} catch (UnauthorizedAccessException) {}
        }
    }

    static void Stage(string path, string tag, string digest, long size, Version installed) {
        Check(Parse(tag) > installed, "忽略旧版本。");
        Check(new FileInfo(path).Length == size && size <= 16 * MB &&
              digest == "sha256:" + Hash(path), "更新包校验失败，继续使用原版本。");
        string tmp = Scratch();
        try {
            string stage = Join(tmp, "next");
            Extract(path, "FolioDesk", stage, 48 * MB);
            var content = new Inventory();
            content.Scan(stage, stage, 0);
            Check(content.Verified(stage, tag), "更新包内的文件与清单不一致。");
            string versions = Join(root, "versions");
            Directory.CreateDirectory(versions);
            Check((File.GetAttributes(versions) & FileAttributes.ReparsePoint) == 0, "版本目录无效。");
            string next = Join(versions, tag);
            Check(!Directory.Exists(next), "该版本已存在。");
            Directory.Move(stage, next);
            try { Activate(tag); }
            catch {
                // Only return the unpublished directory created by this invocation.
                if (Directory.Exists(next) && !Directory.Exists(stage) &&
                    (File.GetAttributes(next) & FileAttributes.ReparsePoint) == 0)
                    Directory.Move(next, stage);
                throw;
            }
        } finally { Cleanup(tmp); }
    }

    static bool Prepared(string tag) {
        try {
            Parse(tag);
            string versions = Join(root,"versions"), folder = Join(versions,tag);
            if (!Directory.Exists(folder)) return false;
            CheckPlain(versions);
            CheckPlain(folder);
            CheckPlain(Join(folder,"app"));
            foreach (string file in new [] { "VERSION", "FolioDesk.exe", "LICENSE",
                          Join("app","DeskUI.class"), Join("app","DeskStart.class") }) {
                string member = Join(folder,file);
                if (!File.Exists(member) || new FileInfo(member).Length == 0) return false;
                CheckPlain(member);
            }
            string metadata = Join(folder,"VERSION");
            return new FileInfo(metadata).Length < 64 && File.ReadAllText(metadata).Trim() == tag.Substring(1);
        } catch (IOException) { return false; }
          catch (InvalidDataException) { return false; }
          catch (UnauthorizedAccessException) { return false; }
    }

    static string Update(bool quiet) {
        string stamp = Join(data,"last-update-check");
        if (quiet && File.Exists(stamp) && DateTime.UtcNow - File.GetLastWriteTimeUtc(stamp) < TimeSpan.FromDays(1)) return "";
        progress("正在检查 GitHub 正式版…");
        var repo = Request(Api);
        Check(Convert.ToInt64(repo["id"]) == 1506892240 && (string)repo["full_name"] == Repo, "发布仓库标识已改变。");
        var release = Request(Api + "/releases/latest");
        Check(!(bool)release["draft"] && !(bool)release["prerelease"], "忽略非正式版。");
        string tag = (string)release["tag_name"];
        Version candidate = Parse(tag);
        if (candidate <= Current) {
            File.WriteAllText(stamp, Current.ToString());
            return "已是最新正式版  " + Current;
        }
        if (File.Exists(Pointer) && File.ReadAllText(Pointer).Trim() == tag && Prepared(tag)) {
            File.WriteAllText(stamp, tag);
            return "已准备好 " + tag + "，请退出后重新打开。";
        }
        string directory = Join(root,"versions",tag);
        Check(!Directory.Exists(directory) && !File.Exists(directory),
              "发现同名或不完整的版本目录。请先核对并移出 versions 下的 " + tag + "，再检查更新。已保留原文件。");
        string name = "FolioDesk-" + candidate + "-windows-x64.zip";
        foreach (Dictionary<string,object> asset in (System.Collections.IEnumerable)release["assets"]) {
            if ((string)asset["name"] != name) continue;
            string url = "https://github.com/" + Repo + "/releases/download/" + tag + "/" + name;
            long size = Convert.ToInt64(asset["size"]);
            string hash = (string)asset["digest"];
            Check((string)asset["browser_download_url"] == url && size > 0 && size <= 16 * MB &&
                  hash != null && Regex.IsMatch(hash, @"\Asha256:[a-f0-9]{64}\z"), "更新包缺少有效的 GitHub 校验信息。");
            Check(new DriveInfo(Path.GetPathRoot(root)).AvailableFreeSpace > 128 * MB, "可用空间不足，未更新。");
            progress("正在下载并校验 " + tag + "…");
            string tmp = Scratch();
            try {
                string zip = Join(tmp,"update.zip");
                using (var dst = File.Create(zip)) Download(url, dst, size, false);
                Stage(zip, tag, hash, size, Current);
                File.WriteAllText(stamp, tag);
                return tag + " 已准备好，下次从便携目录打开时生效。";
            } finally { Cleanup(tmp); }
        }
        throw new IOException("正式版尚未提供匹配的 Windows x64 安装包。");
    }

    static void Launch(string exe, string args, string working, bool wait) {
        var info = new ProcessStartInfo(exe, args);
        info.WorkingDirectory = working;
        info.UseShellExecute = false;
        info.CreateNoWindow = true;
        using (var p = Process.Start(info)) {
            if (wait) {
                if (!p.WaitForExit(60000)) throw new IOException("启动检查超时。");
                Check(p.ExitCode == 0, "Java 启动失败，请检查运行环境。");
            }
        }
    }

    // A single, visible per-user Run value. No machine registration, service or
    // permanent helper. Never infer consent from portable profile files.
    const string StartupKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    const string StartupName = "FolioDesk";
    const int Off = 0, Foreign = 4, Stale = 5, LongPath = 6, On = 10, Delayed = 11;
    const int DelayMilliseconds = 30000;

    static bool Known(int state) { return state == Off || state == On || state == Delayed; }

    static string LoginCommand(string exe, int state) {
        return Quote(exe) + (state == Delayed ? " --login-delayed" : " --login");
    }

    static bool OurLauncher(string exe) {
        if (String.Equals(exe, Join(root,"FolioDesk.exe"),StringComparison.OrdinalIgnoreCase)) return true;
        string folder = Path.GetDirectoryName(exe);
        return !String.IsNullOrEmpty(folder) &&
            String.Equals(Path.GetDirectoryName(folder), Join(root,"versions"),StringComparison.OrdinalIgnoreCase) &&
            Regex.IsMatch(Path.GetFileName(folder), @"\Av[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}\z") &&
            String.Equals(exe, Join(folder,"FolioDesk.exe"),StringComparison.OrdinalIgnoreCase);
    }

    static int ReadStartup(RegistryKey key) {
        if (key == null) return Off;
        object raw = key.GetValue(StartupName, null, RegistryValueOptions.DoNotExpandEnvironmentNames);
        if (raw == null) return Array.Exists(key.GetValueNames(),
            n => String.Equals(n, StartupName, StringComparison.OrdinalIgnoreCase)) ? Foreign : Off;
        string value = raw as string;
        if (value == null || key.GetValueKind(StartupName) != RegistryValueKind.String) return Foreign;
        Match match = Regex.Match(value, "\\A\"([^\"\\x00-\\x1f]+)\" --login(-delayed)?\\z");
        try {
            if (!match.Success || !OurLauncher(match.Groups[1].Value)) return Foreign;
        } catch (ArgumentException) { return Foreign; }
          catch (PathTooLongException) { return Foreign; }
        return match.Groups[2].Success ? Delayed : On;
    }

    static int StartupStatus() {
        using (var key = Registry.CurrentUser.OpenSubKey(StartupKey)) return ReadStartup(key);
    }

    // Only the explicit settings operation may add a missing value. Check again
    // with the writable handle before changing it, including on rollback.
    static int SetStartup(RegistryKey key, int expected, int next) {
        int state = ReadStartup(key);
        if (state == Foreign) return Foreign;
        if (!Known(expected) || !Known(next) || state != expected) return Stale;
        if (next == Off) {
            if (state != Off) key.DeleteValue(StartupName);
        } else {
            string cmd = LoginCommand(Join(here,"FolioDesk.exe"),next);
            if (cmd.Length > 260) return LongPath;
            if (!String.Equals(cmd, key.GetValue(StartupName) as string, StringComparison.OrdinalIgnoreCase))
                key.SetValue(StartupName, cmd, RegistryValueKind.String);
        }
        return ReadStartup(key) == next ? 0 : Stale;
    }

    static int ChangeStartup(string[] args) {
        int expected, next;
        if (args.Length != 3 || !Int32.TryParse(args[1],out expected) || !Int32.TryParse(args[2],out next) ||
                !Known(expected) || !Known(next) || expected == next) return Stale;
        if (next != Off) {
            CheckApplication(here);
            Check(File.Exists(Join(here,"FolioDesk.exe")), "未找到便携版启动器。");
        }
        using (var key = next == Off ? Registry.CurrentUser.OpenSubKey(StartupKey,true)
                                    : Registry.CurrentUser.CreateSubKey(StartupKey)) {
            return key == null ? Stale : SetStartup(key,expected,next);
        }
    }

    static bool RefreshStartup() {
        int current = StartupStatus();
        if (current == Off || current == Foreign) return true;
        // A disabled or changed entry stays that way even if maintenance races it.
        using (var key = Registry.CurrentUser.OpenSubKey(StartupKey,true))
            return key != null && SetStartup(key,current,current) == 0;
    }

    static bool LoginAllowed(int state, bool wait) {
        return state == Delayed || (!wait && state == On);
    }

    static bool LoginReady(bool wait) {
        if (!LoginAllowed(StartupStatus(), wait)) return false;
        if (wait) {
            // Wait before opening the JVM or the launch lock. A manual launch is immediate.
            Thread.Sleep(DelayMilliseconds);
            if (!LoginAllowed(StartupStatus(), true)) return false;
        }
        return Ready(engine);
    }

    const string MenuKey = @"Software\Classes\Directory\shell\FolioDesk.Search";
    const string MenuName = "用 FolioDesk 搜索此目录";
    static string launchArg;

    static string MenuCommand(string exe) { return Quote(exe) + " --folder \"%1\""; }

    static string EncodeDirectory(string value) {
        Check(!String.IsNullOrEmpty(value) && value.Length <= 4096 &&
            Regex.IsMatch(value, @"\A[A-Za-z]:\\[^:\x00-\x1f""]+\z") &&
            Path.GetFullPath(value).Equals(value, StringComparison.OrdinalIgnoreCase),
            "请选择本机的资料目录。");
        return "--folder=" + Convert.ToBase64String(Encoding.UTF8.GetBytes(value));
    }

    static bool OwnedMenu(RegistryKey key) {
        if (key == null || key.ValueCount != 3 || key.SubKeyCount != 1 ||
            key.GetValue(null) as string != MenuName ||
            !String.Equals(key.GetValue("FolioDeskOwner") as string, root, StringComparison.OrdinalIgnoreCase)) return false;
        string icon = key.GetValue("Icon") as string;
        if (icon == null || !icon.StartsWith("\"") || !icon.EndsWith("\"") || icon.Length < 3) return false;
        string exe = icon.Substring(1, icon.Length - 2);
        if (!OurLauncher(exe)) return false;
        using (var command = key.OpenSubKey("command")) {
            return command != null && command.ValueCount == 1 && command.SubKeyCount == 0 &&
                   command.GetValue(null) as string == MenuCommand(exe);
        }
    }

    static void WriteMenu(RegistryKey key) {
        string exe = Join(here, "FolioDesk.exe");
        using (var command = key.CreateSubKey("command")) command.SetValue("", MenuCommand(exe), RegistryValueKind.String);
        key.SetValue("Icon", Quote(exe), RegistryValueKind.String);
        key.SetValue("FolioDeskOwner", root, RegistryValueKind.String);
        key.SetValue("", MenuName, RegistryValueKind.String);
    }

    // Only the explicit enable action may create this per-user registration.
    // 0 = present or action succeeded, 3 = absent, 4 = unknown owner or changed values.
    static int Menu(string mode) {
        using (var existing = Registry.CurrentUser.OpenSubKey(MenuKey)) {
            if (existing == null) {
                if (mode != "--menu-enable") return 3;
            } else {
                if (!OwnedMenu(existing)) return 4;
                if (mode == "--menu-status") return 0;
                if (mode == "--menu-refresh" && (existing.GetValue("Icon") as string) == Quote(Join(here,"FolioDesk.exe"))) return 0;
            }
        }
        if (mode == "--menu-disable") {
            using (var key = Registry.CurrentUser.OpenSubKey(MenuKey, true)) {
                if (!OwnedMenu(key)) return 4;
                key.DeleteSubKey("command");
                key.DeleteValue("Icon");
                key.DeleteValue("FolioDeskOwner");
                key.DeleteValue("");
                if (key.SubKeyCount != 0 || key.ValueCount != 0) return 4;
            }
            Registry.CurrentUser.DeleteSubKey(MenuKey);
            return 0;
        }
        if (mode == "--menu-refresh" && !IsActive()) return 4;
        if (mode != "--menu-refresh" && mode != "--menu-enable") return 4;
        using (var key = mode == "--menu-enable" ? Registry.CurrentUser.CreateSubKey(MenuKey)
                                                  : Registry.CurrentUser.OpenSubKey(MenuKey,true)) {
            if (key == null || (!(mode == "--menu-enable" && key.ValueCount == 0 && key.SubKeyCount == 0) && !OwnedMenu(key))) return 4;
            WriteMenu(key);
            return OwnedMenu(key) ? 0 : 1;
        }
    }

    static bool IsActive() {
        return here != root && File.Exists(Pointer) && File.ReadAllText(Pointer).Trim() == "v" + Current &&
            new DirectoryInfo(here).FullName.Equals(Join(root,"versions","v" + Current), StringComparison.OrdinalIgnoreCase);
    }

    // File-set fingerprints of the published bundles that predate MANIFEST.sha256.
    // Keyed by version to prevent treating arbitrary directories as managed updates.
    static readonly Dictionary<string,string> Legacy = new Dictionary<string,string> {
        { "v1.0.0", "f99dd093acb58eee5342593eac2bea50b227c67cccc1f04007e5ae66f38a1b6f" },
        { "v1.0.1", "524bc2f51f96a5d4dc5f8bd6ef66f5e7982f8d80cc0207efd0effea67ef86d6d" },
        { "v1.1.0", "56561e36bd2af3b4847a2bfe419efcf4d6e3ec51b7816ed285d890f562c99ced" },
        { "v1.3.0", "be725f1545b4ceebcba0f2b85fa4af0582cacf110e5167c736fc0795206ae9f4" }
    };

    static void CheckPlain(string path) {
        FileAttributes attr = File.GetAttributes(path);
        Check((attr & (FileAttributes.ReparsePoint | FileAttributes.ReadOnly)) == 0, "跳过链接或只读文件。");
    }

    sealed class Inventory {
        internal readonly SortedDictionary<string,string> files = new SortedDictionary<string,string>(StringComparer.Ordinal);
        internal readonly List<string> dirs = new List<string>();
        long total;

        internal void Scan(string top, string parent, int depth) {
            Check(depth < 6 && dirs.Count < 32, "目录层数异常。");
            CheckPlain(parent);
            bool any = false;
            foreach (string item in Directory.EnumerateFileSystemEntries(parent)) {
                any = true;
                string path = Path.GetFullPath(item);
                Check(path.StartsWith(top + "\\", StringComparison.OrdinalIgnoreCase), "文件超出版本范围。");
                CheckPlain(path);
                if (Directory.Exists(path)) {
                    Scan(top, path, depth + 1);
                    continue;
                }
                string rel = path.Substring(top.Length + 1).Replace('\\','/');
                Check(files.Count < 4096 && (total += new FileInfo(path).Length) <= 48 * MB, "版本文件异常。");
                if (rel == "MANIFEST.sha256") continue;
                Check(Regex.IsMatch(rel, @"\A(FolioDesk\.exe|LICENSE|README\.md|START\.txt|THIRD_PARTY\.md|VERSION|app/([A-Za-z0-9_$]+\.class|DeskOCR\.ps1)|source/([A-Za-z0-9._/-]+))\z"),
                      "含有未知文件。");
                files.Add(rel, Hash(path));
            }
            Check(any, "文件夹为空。");
            dirs.Add(parent);
        }

        internal string Text() {
            StringBuilder result = new StringBuilder();
            foreach (var item in files) result.Append(item.Value).Append("  ").Append(item.Key).Append('\n');
            return result.ToString();
        }

        internal string Fingerprint() {
            using (var sha = SHA256.Create())
                return BitConverter.ToString(sha.ComputeHash(Encoding.UTF8.GetBytes(Text())))
                    .Replace("-", "").ToLowerInvariant();
        }

        internal bool Verified(string top, string tag) {
            if (!files.ContainsKey("FolioDesk.exe") || !files.ContainsKey("app/DeskUI.class") ||
                !files.ContainsKey("app/DeskStart.class") || !files.ContainsKey("LICENSE") ||
                !files.ContainsKey("VERSION") || File.ReadAllText(Join(top,"VERSION")).Trim() != tag.Substring(1)) return false;
            string manifest = Join(top,"MANIFEST.sha256");
            string known;
            if (Legacy.TryGetValue(tag,out known)) {
                if (File.Exists(manifest)) return false;
                return Fingerprint() == known;
            }
            return Parse(tag) >= new Version(1,6,0) && File.Exists(manifest) &&
                   new FileInfo(manifest).Length <= MB && File.ReadAllText(manifest,Encoding.UTF8) == Text();
        }

        internal void RemoveFiles(string top, string tag) {
            // Validate every member first. Never perform a recursive deletion.
            string manifest = Join(top,"MANIFEST.sha256");
            foreach (string path in dirs) CheckPlain(path);
            foreach (var entry in files) {
                string path = Join(top,entry.Key);
                CheckPlain(path);
                using (var file = File.Open(path,FileMode.Open,FileAccess.Read,FileShare.None)) {}
                Check(Hash(path) == entry.Value,"保留已变化的版本。");
            }
            Check(Verified(top,tag),"保留未核实的版本。");
            foreach (var entry in files) {
                string path = Path.GetFullPath(Join(top,entry.Key));
                Check(path.StartsWith(top + "\\", StringComparison.OrdinalIgnoreCase),"路径异常。");
                CheckPlain(path);
                Check(Hash(path) == entry.Value,"保留已变化的版本。");
                File.Delete(path);
            }
            if (!Legacy.ContainsKey(tag) && File.ReadAllText(manifest,Encoding.UTF8) == Text()) File.Delete(manifest);
            foreach (string path in dirs) Directory.Delete(path, false);
        }
    }

    static void Prune(string basePath, Version active) {
        string versions = Path.GetFullPath(Join(basePath,"versions"));
        if (!Directory.Exists(versions)) return;
        CheckPlain(basePath);
        CheckPlain(versions);
        var candidates = new List<Version>();
        foreach (string path in Directory.EnumerateDirectories(versions)) {
            string tag = Path.GetFileName(path);
            if (!Regex.IsMatch(tag, @"\Av[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}\z")) continue;
            try {
                Version number = Parse(tag);
                if (number < active && tag == "v" + number) candidates.Add(number);
            } catch (InvalidDataException) {}
        }
        candidates.Sort();
        candidates.Reverse();
        bool keptPrevious = false;
        foreach (Version number in candidates) {
            string tag = "v" + number, top = Path.GetFullPath(Join(versions,tag));
            if (!String.Equals(Path.GetDirectoryName(top),versions,StringComparison.OrdinalIgnoreCase) ||
                String.Equals(top,here,StringComparison.OrdinalIgnoreCase)) continue;
            try {
                Inventory inventory = new Inventory();
                inventory.Scan(top, top, 0);
                if (!inventory.Verified(top,tag)) continue;
                if (!keptPrevious) { keptPrevious = true; continue; }
                inventory.RemoveFiles(top,tag);
            } catch (IOException) {} catch (UnauthorizedAccessException) {} catch (InvalidDataException) {}
        }
    }

    static void Maintain(bool prune) {
        if (!IsActive()) return;
        CheckPlain(root);
        CheckPlain(data);
        CheckPlain(Join(root,"versions"));
        CheckPlain(here);
        using (var held = new FileStream(Join(data,"updates.lock"),FileMode.OpenOrCreate,FileAccess.ReadWrite,FileShare.None)) {
            if (!IsActive()) return;
            int menu = Menu("--menu-refresh");
            bool startupReady = RefreshStartup();
            if (prune && startupReady && (menu == 0 || menu == 3)) Prune(root,Current);
        }
    }

#if TESTING
    static void CheckStartup() {
        // Tests never reference the Windows Run key. Exercise real value types in
        // a unique, temporary leaf and keep any unrelated test value intact.
        string scratch = @"Software\FolioDesk-Check-" + Guid.NewGuid().ToString("N");
        string previous = here;
        try {
            here = Join(root,"versions","v1.8.0");
            using (var key = Registry.CurrentUser.CreateSubKey(scratch)) {
                key.SetValue("Keep","other");
                Check(ReadStartup(key)==Off && SetStartup(key,On,On)==Stale && ReadStartup(key)==Off,
                    "Maintenance created a disabled startup entry");
                Check(SetStartup(key,Off,On)==0 && ReadStartup(key)==On &&
                    (string)key.GetValue(StartupName)==Quote(Join(here,"FolioDesk.exe"))+" --login",
                    "Incorrect immediate startup command");
                Check(SetStartup(key,Off,Delayed)==Stale && ReadStartup(key)==On, "Stale edit");
                Check(SetStartup(key,On,Delayed)==0 && ReadStartup(key)==Delayed, "Delayed startup");
                here = Join(root,"versions","v1.9.0");
                Check(SetStartup(key,Delayed,Delayed)==0 &&
                    (string)key.GetValue(StartupName)==Quote(Join(here,"FolioDesk.exe"))+" --login-delayed",
                    "Update dropped the delay or retained an obsolete path");
                Check(SetStartup(key,Delayed,Off)==0 && ReadStartup(key)==Off, "Removal");
                foreach (string value in new [] { LoginCommand(Join(root,"another copy","FolioDesk.exe"),On),
                        Quote(Join(here,"FolioDesk.exe"))+" --login --other", "unrelated", "" }) {
                    key.SetValue(StartupName,value);
                    Check(SetStartup(key,On,Off)==Foreign && SetStartup(key,Off,On)==Foreign &&
                        (string)key.GetValue(StartupName)==value, "Modified a foreign installation");
                }
                key.SetValue(StartupName,17,RegistryValueKind.DWord);
                Check(SetStartup(key,On,Off)==Foreign && (int)key.GetValue(StartupName)==17 &&
                    (string)key.GetValue("Keep")=="other","Changed foreign settings");
                key.DeleteValue(StartupName);
                key.DeleteValue("Keep");
            }
            Check(DelayMilliseconds==30000 && LoginAllowed(On,false) && LoginAllowed(Delayed,true) &&
                  LoginAllowed(Delayed,false) && !LoginAllowed(Off,false) && !LoginAllowed(On,true) &&
                  !LoginAllowed(Foreign,false), "Logon timing or cancellation");
        } finally {
            here = previous;
            Registry.CurrentUser.DeleteSubKey(scratch,false);
        }
    }

    static void CheckMaintenance(string zip) {
        string sample = @"D:\资料 测试\合同 & 内部";
        Check(MenuCommand(@"D:\portable app\FolioDesk.exe") == "\"D:\\portable app\\FolioDesk.exe\" --folder \"%1\"", "Explorer quoting");
        string encoded = EncodeDirectory(sample);
        Check(Encoding.UTF8.GetString(Convert.FromBase64String(encoded.Substring(9))) == sample, "Folder roundtrip");
        foreach (string bad in new [] { @"\\host\share", @"C:\", @"D:\a\..\b", "C:\\a\" --check" }) {
            bool refused = false;
            try { EncodeDirectory(bad); } catch (InvalidDataException) { refused = true; }
            Check(refused,"Expected folder rejection");
        }
        // All cleanup tests operate inside the updater's private, disposable sandbox.
        string sandbox = Join(root,"test-versions"), versions = Join(sandbox,"versions");
        foreach (string name in new [] { "v1.6.1", "v1.6.2", "v1.6.3", "v1.6.4", "v1.6.5", "v1.6.6" }) {
            string target = Join(versions,name);
            Extract(zip,"FolioDesk",target,48 * MB);
            File.WriteAllText(Join(target,"VERSION"),name.Substring(1));
            Inventory inv = new Inventory();
            inv.Scan(target,target,0);
            File.WriteAllText(Join(target,"MANIFEST.sha256"),inv.Text(),new UTF8Encoding(false));
            Check(inv.Verified(target,name),"Fixture did not validate");
        }
        File.AppendAllText(Join(versions,"v1.6.1","README.md"),"changed");
        File.WriteAllText(Join(versions,"v1.6.2","source","private.txt"),"custom");
        Directory.CreateDirectory(Join(versions,"v1.6.3","empty"));
        File.WriteAllText(Join(sandbox,"settings.txt"),"not a version");
        Prune(sandbox,new Version(1,6,6));
        Check(!Directory.Exists(Join(versions,"v1.6.4")) && Directory.GetDirectories(versions).Length == 5 &&
              File.ReadAllText(Join(versions,"v1.6.2","source","private.txt")) == "custom" &&
              File.Exists(Join(versions,"v1.6.5","FolioDesk.exe")) && File.Exists(Join(versions,"v1.6.6","FolioDesk.exe")) &&
              File.Exists(Join(sandbox,"settings.txt")), "Version cleanup boundary");
    }
#endif

    static bool Redirect() {
        // Folder and logon commands may point at the previous bundle until maintenance.
        if ((here != root && launchArg == null) || !File.Exists(Pointer)) return false;
        try {
            string tag = File.ReadAllText(Pointer).Trim();
            if (Parse(tag) <= Current) return false;
            string next = Join(root,"versions",tag);
            if (!Prepared(tag)) return false;
            Launch(Join(next,"FolioDesk.exe"), launchArg ?? "", next, false);
            return true;
        } catch { return false; }
    }

    static void CheckApplication(string top) {
        var inv = new Inventory();
        inv.Scan(top, Join(top, "app"), 0);
        Check(inv.files.ContainsKey("app/DeskOCR.ps1") && inv.Fingerprint() == BuildInfo.AppHash,
              "应用文件与启动器不匹配，请重新解压完整便携包。");
    }

    static void RunEngine(bool verify) {
        CheckApplication(here);
        Prepare();
        progress("正在启动本地搜索…");
        string cp = Join(here, "app") + ";lib/*;lang";
        string args = "-Xmx128m -Djava.library.path=lib " + Quote("-Ddesk.home=" + data) +
            " -cp " + Quote(cp) + (verify ? " PortableProbe" : " DeskStart" + (launchArg == null ? "" : " " + launchArg));
        Launch(Join(engine, "jre", "bin", "javaw.exe"), args, engine, true);
    }

    // Work on a private staging directory. Never replace a running program or the user's data.
    static string Work(string mode) {
        bool update = mode == "--check" || mode == "--silent";
        using (var held = new FileStream(Join(data,update ? "updates.lock" : "launch.lock"),
                                         FileMode.OpenOrCreate,FileAccess.ReadWrite,FileShare.None)) {
            if (update) return Update(mode=="--silent");
            RunEngine(mode=="--verify");
            return "";
        }
    }

    static string WithProgress(string mode) {
        string result = ""; Exception failure = null;
        using (var dialog = new Form()) {
            dialog.Text = "FolioDesk  ·  " + Current;
            dialog.StartPosition = FormStartPosition.CenterScreen;
            dialog.FormBorderStyle = FormBorderStyle.FixedDialog;
            dialog.ClientSize = new Size(460,124);
            dialog.ControlBox = false;
            dialog.BackColor = Color.White;
            var status = new Label { Left=24, Top=25, Width=420, Height=34, Text="正在准备 FolioDesk…",
                Font=new Font("Microsoft YaHei UI",11), ForeColor=Color.FromArgb(30,53,90) };
            var bar = new ProgressBar { Left=25, Top=76, Height=10, Width=410, Style=ProgressBarStyle.Marquee };
            dialog.Controls.Add(status); dialog.Controls.Add(bar);
            progress = delegate(string s) { dialog.BeginInvoke(new Action(delegate(){status.Text=s;})); };
            dialog.Shown += delegate {
                ThreadPool.QueueUserWorkItem(delegate {
                    try { result=Work(mode); } catch (Exception e) { failure=e; }
                    finally { dialog.BeginInvoke(new Action(dialog.Close)); }
                });
            };
            Application.Run(dialog);
        }
        if (failure != null) throw failure;
        return result;
    }

    [STAThread]
    static int Main(string[] args) {
        string mode = args.Length == 0 ? "" : args[0];
        bool menu = mode=="--menu-enable" || mode=="--menu-disable" || mode=="--menu-status" || mode=="--menu-refresh";
        bool startup = mode=="--startup-status" || mode=="--startup-set";
        bool login = mode=="--login" || mode=="--login-delayed";
        bool quiet = mode=="--silent" || mode=="--verify" || mode=="--test-update" || mode=="--maintain" ||
                     mode=="--maintain-no-prune" || menu || startup || login;
        try {
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
            Check(Environment.Is64BitOperatingSystem, "需要 Windows x64。");
            Check(here.IndexOf(';') < 0 && !here.StartsWith(@"\\"), "请解压到不包含分号的本地目录。");
            var me = new DirectoryInfo(here);
            if (me.Parent != null && me.Parent.Name == "versions" && me.Name == "v" + Current)
                root = me.Parent.Parent.FullName;
            data = Join(root, "data");
            engine = Join(root, "runtime-1.1.27");
#if TESTING
            if (mode == "--test-update") {
                // Do not nest two staging directories below a long checkout path.
                root = Path.GetFullPath(Path.GetTempPath()).TrimEnd('\\');
                string parent = root, scratch = Scratch();
                try {
                    root = scratch; data = Join(root,"data"); Directory.CreateDirectory(data);
                    string zip = args[1]; long size = new FileInfo(zip).Length;
                    string tag = "v"+Current, digest = "sha256:"+Hash(zip);
                    bool rejected = false;
                    try { Stage(zip,tag,"sha256:wrong",size,new Version(0,0,0)); }
                    catch (InvalidDataException) { rejected=true; }
                    Check(rejected && !File.Exists(Pointer), "Tampered ZIP accepted");
                    // A blocked pointer must leave no orphan version that prevents a retry.
                    Directory.CreateDirectory(Pointer);
                    rejected = false;
                    try { Stage(zip,tag,digest,size,new Version(0,0,0)); }
                    catch (IOException) { rejected=true; }
                    catch (UnauthorizedAccessException) { rejected=true; }
                    Check(rejected && !Directory.Exists(Join(root,"versions",tag)) &&
                          Directory.GetFiles(data, "active-*").Length == 0, "Failed activation left an orphan");
                    Directory.Delete(Pointer);
                    File.WriteAllText(Pointer, "v0.0.0");
                    Stage(zip,tag,digest,size,new Version(0,0,0));
                    Check(File.ReadAllText(Pointer)==tag && Prepared(tag), "Activation failed");
                    Check(!Prepared("v9.9.9"), "An absent update was considered ready");
                    string startClass = Join(root,"versions",tag,"app","DeskStart.class");
                    File.Move(startClass,startClass + ".held");
                    Check(!Prepared(tag),"A damaged update was considered ready");
                    File.Move(startClass + ".held",startClass);
                    string activeDir = Join(root, "versions", tag);
                    CheckApplication(activeDir);
                    byte[] original = File.ReadAllBytes(startClass);
                    byte[] changed = (byte[])original.Clone();
                    changed[changed.Length - 1] ^= 1;
                    File.WriteAllBytes(startClass,changed);
                    rejected = false;
                    try { CheckApplication(activeDir); } catch (InvalidDataException) { rejected=true; }
                    Check(rejected,"A modified class was accepted");
                    File.WriteAllBytes(startClass,original);
                    CheckApplication(activeDir);
                    rejected = false;
                    try { Stage(zip,tag,digest,size,Current); } catch (InvalidDataException) { rejected=true; }
                    Check(rejected,"Rollback accepted");
                    CheckStartup();
                    CheckMaintenance(zip);
                    return 0;
                } finally { root=parent; Cleanup(scratch); }
            }
#endif
            if (menu) return Menu(mode);
            if (mode=="--startup-status") return StartupStatus();
            if (mode=="--startup-set") return ChangeStartup(args);
            if (mode=="--maintain" || mode=="--maintain-no-prune") { Maintain(mode=="--maintain"); return 0; }
            if (login || mode=="--show") {
                if (args.Length != 1) return 1;
                if (login && !LoginReady(mode=="--login-delayed")) return 0;
                // A redirected delayed launch has already waited in the original launcher.
                launchArg = login ? "--login" : "--show";
                mode = "";
            } else if (mode=="--folder") {
                Check(args.Length==2,"缺少目录参数。");
                launchArg = EncodeDirectory(args[1]);
                mode = "";
            } else if (mode.StartsWith("--folder=",StringComparison.Ordinal)) {
                Check(args.Length==1 && mode.Length<=18000 && Regex.IsMatch(mode,@"\A--folder=[a-zA-Z0-9+/]+=*\z"),"目录参数无效。");
                launchArg = mode;
                mode = "";
            }
            if (mode=="" && Redirect()) return 0;
            Directory.CreateDirectory(data);
            Application.EnableVisualStyles();
            string message = (!quiet && (mode=="--check" || !Ready(engine))) ? WithProgress(mode) : Work(mode);
            if (!quiet && message!="") MessageBox.Show(message,"FolioDesk",MessageBoxButtons.OK,MessageBoxIcon.Information);
            return 0;
        } catch (Exception e) {
            string detail = e is PathTooLongException ?
                "路径过长。请退出后把便携文件夹移到更短的本地路径，保留 data 和 versions，再重试。" : e.Message;
            if (!quiet) MessageBox.Show(detail,"FolioDesk",MessageBoxButtons.OK,MessageBoxIcon.Warning);
            else Console.Error.WriteLine(detail);
            return 1;
        }
    }
}
