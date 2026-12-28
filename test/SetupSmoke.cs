// SPDX-License-Identifier: EPL-1.0
// Compiled only as a stand-alone smoke-test executable, never a setup option.
#if INSTALL_TEST
using System;
using System.IO;
using Microsoft.Win32;

internal static class SetupSmoke {
    [STAThread]
    public static int Main(string[] args) {
        try {
            System.Net.ServicePointManager.SecurityProtocol = System.Net.SecurityProtocolType.Tls12;
            Portable.RunSetupTests(args);
            return 0;
        } catch (Exception e) { Console.Error.WriteLine(e); return 1; }
    }
}

internal static partial class Portable {
    static void Reject(Action action, string reason) {
        try { action(); } catch (InvalidDataException) { return; }
        throw new InvalidDataException("Expected rejection: " + reason);
    }

    static void TestLinks(bool present) {
        foreach (string folder in new string[]{desktopFolder,menuFolder})
            Check(File.Exists(Join(folder,"FolioDesk.lnk")) == present, "Unexpected link state");
    }

    internal static void RunSetupTests(string[] args) {
        string temp = Path.GetTempPath(), stage = NewStage(temp);
        string sub = @"Software\FolioDesk-QA-" + Guid.NewGuid().ToString("N");
        try {
            sandbox = true;
            installHome = Join(stage, "本地 部署", "FolioDesk");
            registration = sub;
            desktopFolder = Join(stage,"Desktop");
            menuFolder = Join(stage,"Programs");
            SetRoot(installHome);
            string beside = args.Length == 0 ? Join(stage,"online") : Path.GetFullPath(args[0]);
            string upstream = Join(beside, EngineName + ".zip");
            if (args.Length != 0) Check(File.Exists(upstream) && Hash(upstream) == EngineHash,"Offline ZIP missing or unexpected");
            progress = delegate(string s) { if (!s.Contains(" / 117 MB")) Console.WriteLine(s); };
            VerifyPayload();
            System.Windows.Forms.Application.EnableVisualStyles();
            Check(ShowProgress(false,delegate {
                progress("首次准备运行环境    17 / 117 MB");
                progress("正在校验并解压官方运行环境…");
                beforeCommit();
                return true;
            }) == 0,"Hidden progress window did not finish");
            Check(!Directory.Exists(installHome) && OwnedDigest() == null, "Self-test touched target");
            Directory.CreateDirectory(installHome);
            string loose = Join(installHome,"private.txt");
            File.WriteAllText(loose,"keep");
            Reject(delegate { Install(beside); }, "unowned directory");
            Check(File.ReadAllText(loose) == "keep","Unowned file overwritten");
            File.Delete(loose);
            using (var key = Registry.CurrentUser.CreateSubKey(sub)) key.SetValue("DisplayName","Foreign");
            Reject(delegate { Install(beside); }, "foreign registry key");
            using (var key = Registry.CurrentUser.OpenSubKey(sub)) Check((string)key.GetValue("DisplayName") == "Foreign","Registry overwrite");
            Registry.CurrentUser.DeleteSubKey(sub);
            Directory.Delete(installHome,false);
            string bad = Join(stage,"bad");
            Directory.CreateDirectory(bad);
            File.WriteAllText(Join(bad, EngineName + ".zip"), "invalid");
            Reject(delegate { Install(bad); }, "corrupt offline archive");
            Check(!Directory.Exists(installHome) && OwnedDigest() == null, "Failed install left files or registration");
            TestLinks(false);
            Console.WriteLine("OK payload, foreign directory/key, corrupted ZIP rejected without residue");
            if (args.Length != 0) {
                Action<string> old = progress;
                progress = delegate(string step) {
                    if (step.Contains("校验并解压")) throw new OperationCanceledException();
                };
                bool stopped = false;
                try { Install(beside); } catch (OperationCanceledException) { stopped=true; }
                finally { progress = old; }
                Check(stopped && OwnedDigest() == null && !Directory.Exists(installHome), "Cancelled install left changes");
                Console.WriteLine("OK cancelled setup before extraction");
            }
            Check(Install(beside),"Fresh install or shortcuts failed");
            TestLinks(true);
            string digest = OwnedDigest();
            var owned = ReadRecord(digest);
            Check(owned.Count > 316 && owned.ContainsKey("installer-source/Setup.cs") &&
                  owned.ContainsKey("source/packaging/Portable.cs") && owned.ContainsKey("THIRD_PARTY.md") &&
                  owned.ContainsKey(RuntimeDir+"/misc/licenses.zip"),"Incomplete sources, notices or runtime");
            Check(!File.Exists(Join(installHome,EngineName + ".zip")), "Copied upstream zip retained");
            Reject(delegate { Member(installHome, "app/../../other"); }, "escape path");
            Reject(delegate { Member(installHome, "data/settings"); }, "data receipt");
            VerifyExisting(owned);
            Launch(ProgramPath,"--verify",installHome,true);
            Console.WriteLine("OK real runtime and launcher, receipt: " + owned.Count + " files");
            string cfg = Join(data, "desk.properties");
            string index = Join(data, "indexes", "keep.txt");
            Directory.CreateDirectory(Path.GetDirectoryName(index));
            File.WriteAllText(cfg,"keep=true");
            File.WriteAllText(index,"untouched");
            string pointer = Join(data, "active-version");
            File.WriteAllText(pointer,"v"+Current);
            string java = Join(engine,"jre","bin","javaw.exe");
            DateTime stamp = File.GetLastWriteTimeUtc(java);
            string link = Join(desktopFolder,"FolioDesk.lnk");
            File.Delete(link);
            Check(Install(bad), "Reinstall should not touch bad offline ZIP");
            TestLinks(true);
            Check(OwnedDigest() == digest && File.GetLastWriteTimeUtc(java) == stamp &&
                File.ReadAllText(cfg) == "keep=true" && File.ReadAllText(index) == "untouched" &&
                File.ReadAllText(pointer) == "v"+Current,"Reinstall changed runtime or profile");
            Console.WriteLine("OK same-version reinstall reused runtime, kept data, repaired shortcut");
            string ledger = File.ReadAllText(Ledger);
            File.AppendAllText(Ledger,"unexpected");
            Reject(delegate { RemoveManaged(); }, "changed receipt");
            Check(File.Exists(ProgramPath) && OwnedDigest() == digest,"Broken receipt changed installation");
            File.WriteAllText(Ledger, ledger, Utf8Plain);
            string zip = Join(stage,"update.zip");
            Resource("FolioDesk.zip",zip);
            string updated = Join(installHome,"versions","v"+Current);
            Extract(zip,"FolioDesk",updated,48 * MB);
            Check(RemoveManaged(), "Clean uninstall incomplete");
            TestLinks(false);
            Check(!File.Exists(ProgramPath) && !Directory.Exists(updated) && !Directory.Exists(engine) &&
                  OwnedDigest() == null && File.ReadAllText(cfg) == "keep=true" && File.ReadAllText(index) == "untouched",
                  "Uninstall safety or cleanup failure");
            Console.WriteLine("OK changed receipt rejected, version/shortcuts/registration removed, profile preserved");
            // Reinstall over the retained data only when there is a real offline package.
            if (args.Length != 0) {
                File.WriteAllText(link,"foreign-link");
                Check(!Install(beside) && File.ReadAllText(link) == "foreign-link", "Unexpected overwrite of foreign link");
                Check(File.ReadAllText(cfg) == "keep=true" && File.ReadAllText(index) == "untouched", "Retained profile changed");
                string readme = Join(installHome, "README.md");
                File.WriteAllText(readme,"changed");
                File.WriteAllText(loose,"user");
                Reject(delegate { Install(bad); }, "modified installed file");
                Check(!RemoveManaged() && File.ReadAllText(readme) == "changed" &&
                    File.ReadAllText(loose) == "user" && File.ReadAllText(cfg) == "keep=true" &&
                    File.ReadAllText(link) == "foreign-link" && Hash(upstream) == EngineHash, "Unowned item removed");
                Console.WriteLine("OK reinstalled over retained data, preserved modified/foreign files, link and original ZIP");
            }
            Check(Directory.GetDirectories(Path.GetDirectoryName(installHome),".fd-*").Length == 0,
                  "Install scratch folder left behind");
            Console.WriteLine("SETUP TESTS PASSED");
        } finally {
            using (var existing = Registry.CurrentUser.OpenSubKey(sub,true)) {
                if (existing != null)
                    foreach (string entry in existing.GetValueNames()) existing.DeleteValue(entry);
            }
            Registry.CurrentUser.DeleteSubKey(sub,false);
            Discard(temp,stage);
        }
    }
}
#endif
