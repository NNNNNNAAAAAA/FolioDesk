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

// Only FolioDesk code is shipped. The unmodified engine comes from its publisher.
internal static class Portable {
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
                    } catch (Exception e) { failure = e; }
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
            Check(File.Exists(Join(stage, "FolioDesk.exe")) && File.Exists(Join(stage, "app", "DeskUI.class")) &&
                File.Exists(Join(stage, "app", "DeskStart.class")) && File.Exists(Join(stage, "LICENSE")) &&
                File.ReadAllText(Join(stage, "VERSION")).Trim() == tag.Substring(1), "更新内容不完整。");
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
        if (File.Exists(Pointer) && File.ReadAllText(Pointer).Trim() == tag) {
            File.WriteAllText(stamp, tag);
            return "已准备好 " + tag + "，请退出后重新打开。";
        }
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

    static bool Redirect() {
        if (here != root || !File.Exists(Pointer)) return false;
        try {
            string tag = File.ReadAllText(Pointer).Trim();
            if (Parse(tag) <= Current) return false;
            string next = Join(root,"versions",tag);
            if (!File.Exists(Join(next,"app","DeskUI.class"))) return false;
            Launch(Join(next,"FolioDesk.exe"), "", next, false);
            return true;
        } catch { return false; }
    }

    static void RunEngine(bool verify) {
        Prepare();
        progress("正在启动本地搜索…");
        string cp = Join(here, "app") + ";lib/*;lang";
        string args = "-Xmx128m -Djava.library.path=lib " + Quote("-Ddesk.home=" + data) +
            " -cp " + Quote(cp) + (verify ? " PortableProbe" : " DeskStart");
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
        bool quiet = mode=="--silent" || mode=="--verify" || mode=="--test-update";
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
                    Check(File.ReadAllText(Pointer)==tag, "Activation failed");
                    rejected = false;
                    try { Stage(zip,tag,digest,size,Current); } catch (InvalidDataException) { rejected=true; }
                    Check(rejected,"Rollback accepted");
                    return 0;
                } finally { root=parent; Cleanup(scratch); }
            }
#endif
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
