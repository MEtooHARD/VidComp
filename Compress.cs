// Compress - shrink video/audio to fit under a file size, from the Explorer right-click menu.
// Single file, built with the C# 5 compiler that ships with Windows (see build.cmd).

using System;
using System.Collections;
using System.Collections.Generic;
using System.Collections.Specialized;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Globalization;
using System.IO;
using System.IO.Pipes;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;

[assembly: System.Reflection.AssemblyTitle("Compress")]
[assembly: System.Reflection.AssemblyVersion("1.1.0.0")]

static class Program
{
    public const string SettingsKey = @"HKEY_CURRENT_USER\Software\CompressTool";

    [DllImport("kernel32.dll")]
    static extern uint SetErrorMode(uint mode);

    [STAThread]
    static int Main(string[] args)
    {
        SetErrorMode(1);   // a broken ffmpeg reports through our window, not a system popup

        double size = 0;
        bool quiet = false, trim = false;
        var paths = new List<string>();

        for (int i = 0; i < args.Length; i++)
        {
            switch (args[i])
            {
                case "--install": return ShellMenu.TryInstall(null) ? 0 : 1;
                case "--uninstall": ShellMenu.Uninstall(); return 0;
                case "--quiet": quiet = true; break;
                case "--trim": trim = true; break;   // opens the trim window for each file
                case "--size":
                    if (++i >= args.Length || !double.TryParse(args[i], NumberStyles.Float, CultureInfo.InvariantCulture, out size) || size <= 0)
                        return 2;
                    break;
                default: paths.Add(Path.GetFullPath(args[i])); break;
            }
        }

        if (quiet) return RunQuiet(paths, size);
        ShellMenu.Repair();

        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);

        // Explorer starts one process per selected file, so later ones hand their file to the first window.
        for (int attempt = 0; attempt < 10; attempt++)
        {
            bool first;
            using (new Mutex(false, Handoff.Name, out first))
            {
                if (first)
                {
                    Application.Run(new MainForm(paths, size, trim));
                    return 0;
                }
            }
            if (Handoff.Send(paths, size, trim)) return 0;
        }
        return 1;
    }

    // No window: "Compress.exe --quiet --size 20 file..." for scripts. Exit code 1 if anything failed or stayed over the limit.
    static int RunQuiet(List<string> paths, double size)
    {
        if (size <= 0 || paths.Count == 0) return 2;
        int exit = 0;
        foreach (Job job in paths.SelectMany(p => Job.FromPath(p, size)))
        {
            try
            {
                Outcome o = Encoder.Run(job, delegate { }, CancellationToken.None);
                Console.WriteLine("{0}\t{1}\t{2}", o.Output == null ? "SKIP" : o.OverLimit ? "OVER" : "OK", o.Output ?? job.Path, o.Message);
                if (o.OverLimit) exit = 1;
            }
            catch (Exception e)
            {
                Console.WriteLine("FAIL\t{0}\t{1}", job.Path, e.Message);
                exit = 1;
            }
        }
        return exit;
    }
}

// ---------------------------------------------------------------- jobs

sealed class Job
{
    public string Path;
    public double TargetMb;   // 0 = follow the "Fit under" box until Start is pressed
    public bool Queued;       // started, or added by a preset
    public bool FromFolder;
    public bool Finished;
    public string Output;
    public ListViewItem Row;
    public double TrimStart, TrimEnd;      // the first and last kept frame, as shown
    public double TrimFrom, TrimLength;    // what ffmpeg is given. TrimLength 0 = the whole file

    public bool Trimmed { get { return TrimLength > 0; } }
    public string TrimText { get { return Encoder.Clock(TrimStart) + "\u2013" + Encoder.Clock(TrimEnd); } }

    static readonly Regex OwnOutput = new Regex(@" \(\d+([.,]\d+)?MB\)( \(\d+\))?\.(mp4|mp3|ogg)$", RegexOptions.IgnoreCase);

    // A file is one job. A folder is every media file directly inside it, minus files this tool made.
    public static IEnumerable<Job> FromPath(string path, double size)
    {
        if (!Directory.Exists(path))
            return new[] { new Job { Path = path, TargetMb = size } };

        return Directory.GetFiles(path)
            .Where(f => ShellMenu.Extensions.Contains(System.IO.Path.GetExtension(f).ToLowerInvariant()) && !OwnOutput.IsMatch(f))
            .OrderBy(f => f, StringComparer.CurrentCultureIgnoreCase)
            .Select(f => new Job { Path = f, TargetMb = size, FromFolder = true })
            .ToList();
    }
}

sealed class Outcome
{
    public string Output;     // null when the file was skipped
    public bool OverLimit;    // kept, but the target could not be reached
    public string Message;
}

// ---------------------------------------------------------------- ffmpeg

sealed class AudioTrack
{
    public int Channels;
    public string Title;
}

sealed class MediaInfo
{
    public double Duration, Fps;
    public bool HasVideo;
    public int Width, Height, SampleRate;
    public readonly List<AudioTrack> Tracks = new List<AudioTrack>();

    public static MediaInfo Probe(string path, CancellationToken ct)
    {
        string json = Ffmpeg.Run("ffprobe.exe",
            "-v error -show_entries format=duration:stream=codec_type,width,height,avg_frame_rate,r_frame_rate,channels,sample_rate:stream_tags=title:stream_disposition=attached_pic -of json \"" + path + "\"",
            null, null, ct);

        var root = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(json);
        var info = new MediaInfo();

        object streams;
        if (root.TryGetValue("streams", out streams))
        {
            foreach (Dictionary<string, object> s in (IEnumerable)streams)
            {
                string type = Text(s, "codec_type");
                if (type == "video" && !info.HasVideo)
                {
                    object disposition;   // cover art in music files is reported as a video stream
                    if (s.TryGetValue("disposition", out disposition) && Text((Dictionary<string, object>)disposition, "attached_pic") == "1") continue;
                    info.HasVideo = true;
                    info.Width = (int)Number(Text(s, "width"));
                    info.Height = (int)Number(Text(s, "height"));
                    info.Fps = Number(Text(s, "avg_frame_rate"));
                    if (info.Fps <= 0) info.Fps = Number(Text(s, "r_frame_rate"));
                    if (info.Fps <= 0 || info.Fps > 500) info.Fps = 30;
                }
                else if (type == "audio")
                {
                    object tags;
                    string title = s.TryGetValue("tags", out tags) ? Text((Dictionary<string, object>)tags, "title") : "";
                    info.Tracks.Add(new AudioTrack { Channels = (int)Number(Text(s, "channels")), Title = title });
                    if (info.Tracks.Count == 1) info.SampleRate = (int)Number(Text(s, "sample_rate"));
                }
            }
        }
        if (!info.HasVideo && info.Tracks.Count == 0) throw new Exception("No video or audio in this file");

        object format;
        if (root.TryGetValue("format", out format)) info.Duration = Number(Text((Dictionary<string, object>)format, "duration"));
        if (info.Duration <= 0)
        {
            // Browser recordings often have no duration in the header; read through the file to find it.
            Ffmpeg.Run("ffmpeg.exe", "-nostdin -v error -nostats -progress pipe:1 -i \"" + path + "\" -map 0:V:0? -map 0:a:0? -c copy -f null NUL",
                null, delegate(double seconds) { info.Duration = Math.Max(info.Duration, seconds); }, ct);
        }
        if (info.Duration <= 0) throw new Exception("Could not read the length of this file");
        return info;
    }

    static string Text(Dictionary<string, object> d, string key)
    {
        object v;
        return d.TryGetValue(key, out v) && v != null ? Convert.ToString(v, CultureInfo.InvariantCulture) : "";
    }

    // Parses "29.97" and "30000/1001".
    static double Number(string s)
    {
        string[] parts = s.Split('/');
        double a, b = 1;
        if (!double.TryParse(parts[0], NumberStyles.Float, CultureInfo.InvariantCulture, out a)) return 0;
        if (parts.Length > 1 && !double.TryParse(parts[1], NumberStyles.Float, CultureInfo.InvariantCulture, out b)) return 0;
        return b == 0 ? 0 : a / b;
    }
}

sealed class BitrateTooLow : Exception { }

static class Ffmpeg
{
    public const string InstallCommand = "winget install --id Gyan.FFmpeg -e";

    // For an ffmpeg that is not on PATH: the folder picked in the window.
    public static string ChosenFolder
    {
        get { return Registry.GetValue(Program.SettingsKey, "FfmpegFolder", null) as string; }
        set { Registry.SetValue(Program.SettingsKey, "FfmpegFolder", value); }
    }

    // Null when the ffmpeg in this folder is usable, otherwise what is wrong with it.
    public static string Problem(string folder)
    {
        if (!File.Exists(Path.Combine(folder, "ffprobe.exe")))
            return "ffprobe.exe is missing from that folder. Compress needs both files. They come together in the bin folder of an ffmpeg download.";
        try
        {
            Run(Path.Combine(folder, "ffprobe.exe"), "-version", null, null, CancellationToken.None);
            if (Run(Path.Combine(folder, "ffmpeg.exe"), "-v error -encoders", null, null, CancellationToken.None).Contains("libx264")) return null;
        }
        catch (Exception) { }
        return "That copy of ffmpeg is incomplete. Choose another one, or install the full version with the command in the window.";
    }

    public static bool Installed { get { return Find("ffmpeg.exe") != null && Find("ffprobe.exe") != null; } }

    static string Find(string exe)
    {
        var dirs = new List<string> { AppDomain.CurrentDomain.BaseDirectory, ChosenFolder ?? "" };
        // Also read the saved PATH, so a fresh ffmpeg install works without signing out.
        foreach (var target in new[] { EnvironmentVariableTarget.Process, EnvironmentVariableTarget.User, EnvironmentVariableTarget.Machine })
            dirs.AddRange((Environment.GetEnvironmentVariable("PATH", target) ?? "").Split(';'));

        foreach (string dir in dirs)
        {
            string d = Environment.ExpandEnvironmentVariables(dir.Trim().Trim('"'));
            if (d.Length == 0 || d.IndexOfAny(Path.GetInvalidPathChars()) >= 0) continue;
            string full = Path.Combine(d, exe);
            if (File.Exists(full)) return full;
        }
        return null;
    }

    // Returns stdout. With onTime set, stdout is read as "-progress pipe:1" output and reported in seconds.
    public static string Run(string exe, string args, string workDir, Action<double> onTime, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        string path = Find(exe);
        if (path == null) throw new Exception("ffmpeg was not found. Install it with: " + InstallCommand);
        var psi = new ProcessStartInfo(path, args)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
            WorkingDirectory = workDir ?? Path.GetTempPath()
        };

        var stdout = new StringBuilder();
        var errors = new List<string>();
        using (var p = new Process { StartInfo = psi })
        {
            p.ErrorDataReceived += delegate(object o, DataReceivedEventArgs e) { if (!string.IsNullOrWhiteSpace(e.Data)) errors.Add(e.Data.Trim()); };
            p.Start();
            p.BeginErrorReadLine();
            try { p.PriorityClass = ProcessPriorityClass.BelowNormal; } catch { }   // keep the PC usable meanwhile

            using (ct.Register(delegate { KillTree(p); }))
            {
                string line;
                while ((line = p.StandardOutput.ReadLine()) != null)
                {
                    long us;
                    if (onTime == null) stdout.AppendLine(line);
                    else if (line.StartsWith("out_time_us=") && long.TryParse(line.Substring(12), out us) && us > 0) onTime(us / 1e6);
                }
                p.WaitForExit();
            }
            ct.ThrowIfCancellationRequested();
            if (errors.Any(e => e.Contains("bitrate is too low"))) throw new BitrateTooLow();
            if (p.ExitCode == MissingDll || errors.Any(e => e.Contains("Unknown encoder")))
                throw new Exception("This copy of ffmpeg is incomplete. Install the full one with: " + InstallCommand);
            if (p.ExitCode != 0) throw new Exception(errors.LastOrDefault() ?? exe + " failed (code " + p.ExitCode + ")");
        }
        return stdout.ToString();
    }

    const int MissingDll = unchecked((int)0xC0000135);

    // For the trim window: ffmpeg's output as raw bytes, at normal priority so the picture keeps up while a compression runs.
    public static Process Open(string args)
    {
        string path = Find("ffmpeg.exe");
        if (path == null) throw new Exception("ffmpeg was not found. Install it with: " + InstallCommand);
        var p = new Process { StartInfo = new ProcessStartInfo(path, "-nostdin -v error " + args)
            { UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, WorkingDirectory = Path.GetTempPath() } };
        p.Start();
        return p;
    }

    // Chocolatey and Scoop start ffmpeg through a small launcher, so stop its children as well.
    public static void KillTree(Process p)
    {
        try
        {
            if (p.HasExited) return;
            var psi = new ProcessStartInfo("taskkill.exe", "/T /F /PID " + p.Id) { UseShellExecute = false, CreateNoWindow = true };
            using (var kill = Process.Start(psi)) kill.WaitForExit();
        }
        catch { }
    }
}

// ---------------------------------------------------------------- choosing settings and encoding

sealed class VideoPlan
{
    public double VideoKbps, AudioKbps, Scale, Fps;
    public int AudioRate, ShortSide, Step, LastStep;   // AudioRate 0 = keep the original
    public bool Opus;                        // for sizes AAC cannot reach. Windows' own player has no sound for Opus in MP4
    public bool Potato, Last;
    public long LowestBytes;   // set when the target is below what is possible: roughly what to expect instead

    // Below 720p: picture height and highest frame rate, in the order they are given up.
    static readonly int[,] Small = { { 720, 30 }, { 540, 30 }, { 480, 30 }, { 360, 30 }, { 240, 30 },
        { 144, 30 }, { 144, 15 }, { 96, 15 }, { 96, 10 }, { 64, 10 }, { 48, 5 } };

    // Spend the size budget: take out container and audio, then pick the largest picture the rest can carry.
    // firstStep skips the larger pictures, and maxAudioKbps the better sound, when those have already turned out too big.
    public static VideoPlan For(MediaInfo m, long targetBytes, int firstStep, double maxAudioKbps)
    {
        double total = targetBytes * 8 / 1000.0 / m.Duration;
        var plan = new VideoPlan();
        int tracks = m.Tracks.Count;
        if (tracks > 0)
        {
            double share = total / tracks;
            plan.AudioKbps = share >= 1500 ? 128 : share >= 700 ? 96 : share >= 350 ? 64 : share >= 150 ? 48
                : share >= 90 ? 32 : share >= 50 ? 24 : share >= 30 ? 16 : share >= 12 ? 8
                : share >= 8 ? 4 : Encoder.MinOpusKbps;
            plan.AudioKbps = Math.Min(plan.AudioKbps, maxAudioKbps);
            plan.Opus = plan.AudioKbps < 8;
            plan.AudioRate = plan.AudioKbps >= 48 || plan.Opus ? 0 : plan.AudioKbps == 24 ? 22050 : (int)plan.AudioKbps * 1000;
        }

        int src = Math.Min(m.Width, m.Height);
        var options = new List<KeyValuePair<int, double>> { new KeyValuePair<int, double>(src, m.Fps) };
        foreach (int h in new[] { 1440, 1080, 900, 720 })
            if (h < src) options.Add(new KeyValuePair<int, double>(h, m.Fps));
        if (src < 720) options.Add(new KeyValuePair<int, double>(src, Math.Min(m.Fps, 30)));
        for (int i = 0; i < Small.GetLength(0); i++)
            if (Small[i, 0] <= src) options.Add(new KeyValuePair<int, double>(Small[i, 0], Math.Min(m.Fps, Small[i, 1])));
        options = options.Distinct().ToList();

        for (int i = Math.Min(firstStep, options.Count - 1); i < options.Count; i++)
        {
            plan.Step = i;
            plan.LastStep = options.Count - 1;
            plan.Last = i == plan.LastStep;
            plan.ShortSide = options[i].Key;
            plan.Fps = options[i].Value;
            plan.Scale = (double)plan.ShortSide / src;
            // Fixed-size Opus packets need almost no bookkeeping in the file.
            double audioFrames = plan.Opus ? tracks : tracks * (plan.AudioRate > 0 ? plan.AudioRate : m.SampleRate) / 1024.0;
            double containerKbps = (plan.Fps * 16 + audioFrames * 8.5) * 8 / 1000;
            plan.VideoKbps = total * 0.985 - containerKbps - plan.AudioKbps * tracks;
            if (plan.Last && plan.VideoKbps < 1)
                plan.LowestBytes = (long)((containerKbps + plan.AudioKbps * tracks + 1) * 1000 / 8 * m.Duration);

            // Rough H.264 "looks fine" line: 4500 kbps at 1080p60, scaled by pixel rate.
            double pixelsPerSecond = m.Width * plan.Scale * m.Height * plan.Scale * plan.Fps;
            bool fine = plan.VideoKbps >= 4500 * Math.Pow(pixelsPerSecond / (1920.0 * 1080 * 60), 0.75);
            plan.Potato = !fine || plan.ShortSide < Math.Min(src, 360);
            if (fine) break;
        }
        return plan;
    }
}

// The smallest finished file so far. It is kept even when it is over the limit, so the time spent is never wasted.
sealed class Best
{
    public readonly string Path;
    public long Size = long.MaxValue;
    public string Detail;
    public Best(string path) { Path = path; }
    public bool Exists { get { return Detail != null; } }

    public long Offer(string part, string detail)
    {
        long size = new FileInfo(part).Length;
        if (size < Size)
        {
            File.Delete(Path);
            File.Move(part, Path);
            Size = size;
            Detail = detail;
        }
        return size;
    }
}

// Turns ffmpeg's position in the file into "Compressing 45%, potato quality, 3 min left".
sealed class Pass
{
    public Action<double, string> Report;
    public string Label, Hint;
    public double Duration, Start, Share = 1;   // Start and Share: this pass's part of the progress bar
    public double Expected;                     // seconds this pass should take, when an earlier one can tell
    public double After;                        // time still needed after this pass, as a multiple of this pass
    readonly Stopwatch clock = Stopwatch.StartNew();

    public double Elapsed { get { return clock.Elapsed.TotalSeconds; } }

    public void At(double seconds)
    {
        double done = Math.Max(0, Math.Min(1, seconds / Duration));
        double overall = Start + done * Share;
        string text = Label + " " + (int)Math.Round(overall * 100) + "%" + (Hint == null ? "" : ", " + Hint);

        // Trust the expected time at first, then go by the real speed.
        double total = 0, speedWeight = Expected > 0 ? Math.Min(1, done * 5) : 1;
        if (Expected > 0 || (Elapsed >= 3 && done >= 0.005))
            total = speedWeight * Elapsed / Math.Max(done, 0.0001) + (1 - speedWeight) * Expected;
        if (total > 0) text += ", " + TimeLeft(total * (1 + After) - Elapsed);
        Report(overall, text);
    }

    static string TimeLeft(double seconds)
    {
        if (seconds < 55) return Math.Max(5, (int)Math.Ceiling(seconds / 5) * 5) + " sec left";
        int minutes = (int)Math.Max(1, Math.Round(seconds / 60));
        return minutes < 60 ? minutes + " min left" : minutes / 60 + " h " + minutes % 60 + " min left";
    }
}

static class Encoder
{
    const string PotatoHint = "potato quality";
    public const double MinOpusKbps = 2.5;   // any lower and Opus writes pure silence

    public static Outcome Run(Job job, Action<double, string> report, CancellationToken ct)
    {
        // 1 MB = 1,000,000 bytes: the smaller definition, so the result fits whichever one the site uses.
        long limit = (long)(job.TargetMb * 1000000), target = limit;   // target: what to aim for, which a trim can lower
        var file = new FileInfo(job.Path);
        if (!file.Exists) throw new Exception("File not found");
        if (file.Length <= target && !job.Trimmed) return new Outcome { Message = "Already fits (" + Mb(file.Length) + ")" };

        report(0, "Reading...");
        MediaInfo media = MediaInfo.Probe(job.Path, ct);
        string source = "-i \"" + job.Path + "\"";
        if (job.Trimmed)
        {
            double length = Math.Min(job.TrimLength, media.Duration - job.TrimFrom);
            if (length <= 0) throw new Exception("The trimmed part is past the end of the file");
            // A short part can have far more room than it needs. Allow some more than the same part of the original had
            // (H.264 needs more for the same look than newer formats), but no more: it would only be a bigger file.
            target = Math.Min(target, (long)(file.Length * length / media.Duration * (media.HasVideo ? 1.5 : 1.05)));
            media.Duration = length;
            source = F("-ss {0:0.######} -t {1:0.######} ", job.TrimFrom, length) + source;   // before -i: cuts exactly at the frame
        }
        double audioKbps = target * 8 / 1000.0 / media.Duration * 0.985;
        string ext = media.HasVideo ? ".mp4" : audioKbps >= 96 ? ".mp3" : ".ogg";

        string name = Path.Combine(file.DirectoryName, Path.GetFileNameWithoutExtension(job.Path));
        string output = name + F(" ({0:0.##}MB)", job.TargetMb) + ext;
        if (File.Exists(output) && job.FromFolder) return new Outcome { Message = "Already done" };

        string part = output + ".part";
        var best = new Best(output + ".best.part");
        string temp = Path.Combine(Path.GetTempPath(), "Compress-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(temp);
        try
        {
            if (media.HasVideo) Video(source, part, best, target, media, temp, report, ct);
            else Audio(source, part, best, target, media, audioKbps, temp, report, ct);

            bool over = best.Size > limit;
            if (over) output = name + F(" ({0:0.##}MB)", best.Size / 1e6) + ext;   // named after its real size
            string stem = output.Substring(0, output.Length - ext.Length);
            for (int n = 2; File.Exists(output); n++) output = stem + " (" + n + ")" + ext;
            File.Move(best.Path, output);
            return new Outcome { Output = output, OverLimit = over,
                Message = Mb(best.Size) + (over ? F(", over the {0:0.##} MB limit, ", job.TargetMb) : ", ") + best.Detail };
        }
        finally
        {
            try { File.Delete(part); } catch { }
            try { File.Delete(best.Path); } catch { }
            try { Directory.Delete(temp, true); } catch { }
        }
    }

    // source: "-i file", with the trim in front when there is one.
    static void Video(string source, string part, Best best, long target, MediaInfo m, string temp, Action<double, string> report, CancellationToken ct)
    {
        VideoPlan plan;
        double maxAudio = double.MaxValue;
        for (int step = 0; ; step = Math.Min(plan.Step + 1, plan.LastStep))
        {
            plan = VideoPlan.For(m, target, step, maxAudio);
            string hint = plan.LowestBytes > 0 ? "lowest is about " + Mb(plan.LowestBytes) : plan.Potato ? PotatoHint : null;
            string detail = F("{0}p {1:0}fps", plan.ShortSide, plan.Fps) + (plan.Potato ? ", " + PotatoHint : "");

            // Scaling by a factor (not to a fixed size) stays right for phone videos that carry a rotation flag.
            string filter = F("{0}scale=round(iw*{1:0.######}/2)*2:round(ih*{1:0.######}/2)*2:flags=lanczos",
                plan.Fps < m.Fps - 0.5 ? F("fps={0:0},", plan.Fps) : "", plan.Scale);
            string common = F("-y -nostdin -v error -nostats -progress pipe:1 {0} -map 0:V:0 -vf \"{1}\" -c:v libx264 -preset medium -profile:v high -pix_fmt yuv420p -passlogfile pass",
                source, filter);
            string audio = "";
            if (m.Tracks.Count > 0)
            {
                audio = " -map 0:a" + F(plan.Opus ? " -c:a libopus -b:a {0:0} -vbr off -frame_duration 60 -strict -2" : " -c:a aac -b:a {0:0}", plan.AudioKbps * 1000);
                if (plan.AudioRate > 0) audio += F(" -ar {0}", plan.AudioRate);
                for (int i = 0; i < m.Tracks.Count; i++)
                {
                    audio += F(" -ac:a:{0} {1}", i, plan.AudioKbps < 64 ? 1 : Math.Min(Math.Max(m.Tracks[i].Channels, 1), 2));
                    string title = m.Tracks[i].Title.Replace("\"", "").Replace("\\", "");
                    if (title != "") audio += F(" -metadata:s:a:{0} \"handler_name={1}\"", i, title);   // where MP4 keeps track names
                }
            }

            // Measured: pass 2 takes about as long as pass 1 for tiny pictures, 1.6 times as long from 720p up.
            double ratio = 1 + 0.6 * Math.Max(0, Math.Min(1, (plan.ShortSide - 240) / 480.0));
            double firstShare = 1 / (1 + ratio);

            double kbps = Math.Max(1, plan.VideoKbps);
            var pass = new Pass { Report = report, Label = "Analyzing", Hint = hint, Duration = m.Duration, Share = firstShare, After = ratio };
            Ffmpeg.Run("ffmpeg.exe", common + F(" -b:v {0:0} -pass 1 -an -f null NUL", kbps * 1000), temp, pass.At, ct);
            double expected = pass.Elapsed * ratio;

            long previous = long.MaxValue;
            for (int attempt = 1; attempt <= 4; attempt++)
            {
                pass = new Pass { Report = report, Label = attempt == 1 && step == 0 ? "Compressing" : "Adjusting size", Hint = hint,
                    Duration = m.Duration, Start = firstShare, Share = 1 - firstShare, Expected = expected };
                try
                {
                    Ffmpeg.Run("ffmpeg.exe", common + audio + F(" -b:v {0:0} -pass 2 -sn -dn -map_metadata -1 -map_chapters -1 -movflags +faststart -f mp4 \"{1}\"", kbps * 1000, part), temp, pass.At, ct);
                }
                catch (BitrateTooLow)
                {
                    if (!plan.Last || best.Exists) break;   // x264 cannot go this low at this picture size
                    kbps *= 3;                              // nothing finished yet, so find the lowest it accepts
                    continue;
                }
                expected = pass.Elapsed;

                long size = best.Offer(part, detail);
                if (size <= target) return;

                // Two-pass usually lands within 1-2%; if it went over, take the excess off and redo pass 2.
                // Once that stops helping, move on to a smaller picture.
                if (kbps <= 1 || size > previous * 0.99) break;
                previous = size;
                kbps = Math.Max(1, (kbps - (size - target) * 8 / 1000.0 / m.Duration) * 0.98);
            }
            if (!plan.Last) continue;
            if (plan.AudioKbps > MinOpusKbps)   // the picture cannot shrink any more, but the sound can
            {
                maxAudio = new[] { 96, 64, 48, 32, 24, 16, 8, 4, MinOpusKbps }.First(a => a < plan.AudioKbps);
                continue;
            }
            if (best.Exists) return;
            throw new Exception("Could not compress this video");
        }
    }

    static void Audio(string source, string part, Best best, long target, MediaInfo m, double budget, string temp, Action<double, string> report, CancellationToken ct)
    {
        // MP3 plays everywhere; below 96 kbps Opus sounds far better.
        bool mp3 = budget >= 96;
        double kbps = mp3 ? budget : (budget - 0.45) * 0.98;
        string lowest = !mp3 && kbps < MinOpusKbps ? "lowest is about " + Mb((long)((MinOpusKbps + 0.4) * 1000 / 8 * m.Duration)) : null;
        double expected = 0;

        for (int attempt = 1; attempt <= 5; attempt++)
        {
            kbps = mp3 ? new[] { 320, 256, 224, 192, 160, 128, 112, 96, 80, 64 }.First(b => b <= kbps || b == 64) : Math.Max(MinOpusKbps, kbps);
            string codec = mp3
                ? F("-c:a libmp3lame -b:a {0:0}k -ar {1} -f mp3", kbps, m.SampleRate % 48000 == 0 ? 48000 : 44100)
                : F("-c:a libopus -b:a {0:0} {1} -f ogg", kbps * 1000, kbps < 12 ? "-vbr off -frame_duration 60" : "-vbr constrained");
            int channels = kbps < 32 ? 1 : Math.Min(Math.Max(m.Tracks[0].Channels, 1), 2);
            string potato = kbps < 16 ? PotatoHint : null;

            var pass = new Pass { Report = report, Label = attempt == 1 ? "Compressing" : "Adjusting size", Hint = lowest ?? potato, Duration = m.Duration, Expected = expected };
            Ffmpeg.Run("ffmpeg.exe", F("-y -nostdin -v error -nostats -progress pipe:1 {0} -map 0:a:0 -ac {1} {2} \"{3}\"", source, channels, codec, part), temp, pass.At, ct);
            expected = pass.Elapsed;

            long size = best.Offer(part, F("{0:0} kbps {1}", kbps, mp3 ? "MP3" : "Opus") + (potato == null ? "" : ", " + potato));
            if (size <= target || kbps <= MinOpusKbps) return;
            kbps = (kbps - (size - target) * 8 / 1000.0 / m.Duration) * 0.97;
        }
    }

    public static string Mb(long bytes) { return bytes < 1000000 ? F("{0:0} KB", bytes / 1e3) : F("{0:0.0} MB", bytes / 1e6); }

    // 75.4 -> "1:15.40", 3725 -> "1:02:05.00"
    public static string Clock(double seconds)
    {
        long hundredths = (long)Math.Round(Math.Max(0, seconds) * 100), s = hundredths / 100;
        string rest = F("{0:00}.{1:00}", s % 60, hundredths % 100);
        return s >= 3600 ? F("{0}:{1:00}:", s / 3600, s / 60 % 60) + rest : F("{0}:", s / 60) + rest;
    }

    public static string F(string format, params object[] args) { return string.Format(CultureInfo.InvariantCulture, format, args); }
}

// ---------------------------------------------------------------- sizes offered in the right-click menu

sealed class Preset
{
    public const int Max = 12;   // Windows shows at most 16 entries in a submenu
    public string Name = "";     // optional
    public double Mb;

    public string Label
    {
        get { return Name == "" ? Mb.ToString("0.##") + " MB" : Name + " (" + Mb.ToString("0.##") + " MB)"; }
    }

    public static List<Preset> Defaults()
    {
        return new List<Preset> { new Preset { Name = "Discord", Mb = 20 }, new Preset { Name = "Discord Nitro Basic", Mb = 50 } };
    }

    // Saved as "20|Discord".
    public static List<Preset> Load()
    {
        var saved = Registry.GetValue(Program.SettingsKey, "Presets", null) as string[];
        if (saved == null) return Defaults();
        var presets = new List<Preset>();
        foreach (string line in saved)
        {
            string[] parts = line.Split(new[] { '|' }, 2);
            double mb;
            if (parts.Length == 2 && double.TryParse(parts[0], NumberStyles.Float, CultureInfo.InvariantCulture, out mb) && mb > 0)
                presets.Add(new Preset { Mb = mb, Name = parts[1] });
        }
        return presets;
    }

    public static void Save(List<Preset> presets)
    {
        Registry.SetValue(Program.SettingsKey, "Presets",
            presets.Select(p => p.Mb.ToString("0.##", CultureInfo.InvariantCulture) + "|" + p.Name).ToArray(), RegistryValueKind.MultiString);
    }
}

sealed class PresetForm : Form
{
    readonly DataGridView grid = new DataGridView { Dock = DockStyle.Fill, RowHeadersVisible = false, AllowUserToResizeRows = false, BackgroundColor = SystemColors.Window,
        EditMode = DataGridViewEditMode.EditOnEnter, AutoSizeRowsMode = DataGridViewAutoSizeRowsMode.AllCells, ColumnHeadersHeightSizeMode = DataGridViewColumnHeadersHeightSizeMode.AutoSize };
    public List<Preset> Result;

    public PresetForm(Font font)
    {
        Text = "Right-click menu sizes";
        Font = font;
        AutoScaleDimensions = new SizeF(96, 96);
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(400, 300);
        MinimumSize = new Size(380, 240);
        StartPosition = FormStartPosition.CenterParent;
        ShowIcon = ShowInTaskbar = MinimizeBox = MaximizeBox = false;

        grid.Columns.Add(new DataGridViewTextBoxColumn { HeaderText = "Name (optional)", AutoSizeMode = DataGridViewAutoSizeColumnMode.Fill, MaxInputLength = 40, SortMode = DataGridViewColumnSortMode.NotSortable });
        grid.Columns.Add(new DataGridViewTextBoxColumn { HeaderText = "Size in MB", Width = 100, MaxInputLength = 10, SortMode = DataGridViewColumnSortMode.NotSortable });
        Fill(Preset.Load());

        var ok = new Button { Text = "Save", AutoSize = true };
        var cancel = new Button { Text = "Cancel", AutoSize = true, DialogResult = DialogResult.Cancel };
        var remove = new Button { Text = "Remove", AutoSize = true };
        var reset = new Button { Text = "Reset", AutoSize = true };
        ok.Click += delegate { if (Read()) DialogResult = DialogResult.OK; };
        reset.Click += delegate { Fill(Preset.Defaults()); };
        remove.Click += delegate
        {
            grid.EndEdit();
            if (grid.CurrentRow != null && !grid.CurrentRow.IsNewRow) grid.Rows.Remove(grid.CurrentRow);
        };
        CancelButton = cancel;

        var buttons = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, WrapContents = false, FlowDirection = FlowDirection.RightToLeft };
        buttons.Controls.AddRange(new Control[] { cancel, ok, reset, remove });
        var layout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 3, Padding = new Padding(8) };
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(new Label { Text = "Type in the empty row to add one. \"Custom size...\" is always there.", AutoSize = true, Margin = new Padding(3, 3, 3, 6) }, 0, 0);
        layout.Controls.Add(grid, 0, 1);
        layout.Controls.Add(buttons, 0, 2);
        Controls.Add(layout);
    }

    void Fill(List<Preset> presets)
    {
        grid.CancelEdit();
        grid.Rows.Clear();
        foreach (Preset p in presets) grid.Rows.Add(p.Name, p.Mb.ToString("0.##"));
    }

    // False, pointing at the row, when a size cannot be used.
    bool Read()
    {
        grid.EndEdit();
        var presets = new List<Preset>();
        foreach (DataGridViewRow row in grid.Rows)
        {
            string name = (Convert.ToString(row.Cells[0].Value) ?? "").Trim(), size = (Convert.ToString(row.Cells[1].Value) ?? "").Trim();
            if (name == "" && size == "") continue;
            double mb;
            if (!double.TryParse(size, out mb) || !(mb >= 0.01 && mb <= 100000))
            {
                grid.CurrentCell = row.Cells[1];
                MessageBox.Show(this, (name == "" ? "\"" + size + "\"" : "The size for \"" + name + "\"") + " is not a size in MB. Use a number like 20 or 8.5.", Text);
                return false;
            }
            presets.Add(new Preset { Name = name, Mb = mb });
        }
        if (presets.Count > Preset.Max)
        {
            MessageBox.Show(this, "The menu has room for " + Preset.Max + " sizes.", Text);
            return false;
        }
        Result = presets;
        return true;
    }
}

// ---------------------------------------------------------------- Explorer menu (current user only, no admin)

static class ShellMenu
{
    public static readonly HashSet<string> Extensions = new HashSet<string> {
        ".mp4", ".mkv", ".mov", ".webm", ".avi", ".m4v", ".wmv", ".flv", ".ts", ".m2ts", ".mts", ".mpg", ".mpeg", ".3gp",
        ".mp3", ".wav", ".flac", ".m4a", ".aac", ".ogg", ".opus", ".wma", ".aiff", ".aif" };

    const string Classes = @"Software\Classes\";
    const string Shared = "CompressTool.Menu";   // one submenu definition that every file type points to
    const string Verb = "CompressTool";

    static IEnumerable<string> Parents()
    {
        return Extensions.Select(e => @"SystemFileAssociations\" + e).Concat(new[] { "Directory" }).Select(p => Classes + p + @"\shell\" + Verb);
    }

    public static bool Installed
    {
        get { using (var k = Registry.CurrentUser.OpenSubKey(Classes + Shared)) return k != null; }
    }

    // The exe the menu starts, or null without a menu.
    public static string Target
    {
        get
        {
            using (var shell = Registry.CurrentUser.OpenSubKey(Classes + Shared + @"\shell"))
            {
                string first = shell == null ? null : shell.GetSubKeyNames().FirstOrDefault();
                if (first == null) return null;
                using (var k = shell.OpenSubKey(first + @"\command"))
                {
                    string command = k == null ? null : k.GetValue("") as string;
                    return command == null ? null : command.Split('"').ElementAtOrDefault(1);
                }
            }
        }
    }

    public static bool PointsHere { get { return string.Equals(Target, Application.ExecutablePath, StringComparison.OrdinalIgnoreCase); } }

    // With its exe gone, Windows answers a click on the menu with "choose an app". Opening the moved exe once fixes that.
    // A menu made by an older version gets the new items.
    public static void Repair()
    {
        if (!Installed || InTempFolder) return;
        if (!File.Exists(Target)) Install(Application.ExecutablePath);
        else if (PointsHere && MadeBy < Version) Install(Target);
    }

    const int Version = 2;   // 2: Trim...

    static int MadeBy
    {
        get { using (var k = Registry.CurrentUser.OpenSubKey(Classes + Shared)) { object v = k == null ? null : k.GetValue("Version"); return v is int ? (int)v : 1; } }
    }

    // Opened from inside a zip, a program runs from a temporary copy that is deleted afterwards.
    static bool InTempFolder
    {
        get { return Application.ExecutablePath.StartsWith(Path.GetFullPath(Path.GetTempPath()), StringComparison.OrdinalIgnoreCase); }
    }

    public static bool TryInstall(IWin32Window owner)
    {
        if (InTempFolder)
        {
            MessageBox.Show(owner, "Compress.exe is running from a temporary folder, probably because it was opened from inside a zip.\n\n"
                + "Move it to a permanent folder, open it there, and add the menu again.", "Compress");
            return false;
        }
        Install(Application.ExecutablePath);
        return true;
    }

    // Shows changed presets, without changing which copy of Compress the menu starts.
    public static void Refresh()
    {
        string exe = Target;
        if (exe != null) Install(exe);
    }

    static void Install(string exe)
    {
        Uninstall();
        AddItem(exe, 0, "Custom size...", "");
        AddItem(exe, 1, "Trim...", "--trim ");   // not "Cut": Explorer's own Cut is in the same menu
        List<Preset> presets = Preset.Load();
        for (int i = 0; i < presets.Count; i++)
            // Windows treats a leading @ as a resource and & as a shortcut key.
            AddItem(exe, i + 2, presets[i].Label.TrimStart('@').Replace("&", "&&"), "--size " + presets[i].Mb.ToString("0.##", CultureInfo.InvariantCulture) + " ");
        using (var k = Registry.CurrentUser.CreateSubKey(Classes + Shared)) k.SetValue("Version", Version, RegistryValueKind.DWord);
        foreach (string parent in Parents())
            using (var k = Registry.CurrentUser.CreateSubKey(parent))
            {
                k.SetValue("MUIVerb", "Compress");
                k.SetValue("ExtendedSubCommandsKey", Shared);
                k.SetValue("Icon", "\"" + exe + "\",0");
                k.SetValue("MultiSelectModel", "Player");   // the default hides the item above 15 files
            }
        SHChangeNotify(0x08000000, 0, IntPtr.Zero, IntPtr.Zero);
    }

    static void AddItem(string exe, int position, string text, string options)
    {
        using (var k = Registry.CurrentUser.CreateSubKey(Classes + Shared + @"\shell\" + position.ToString("00")))   // sorted by name
        {
            k.SetValue("MUIVerb", text);
            k.SetValue("MultiSelectModel", "Player");
            using (var c = k.CreateSubKey("command"))
                c.SetValue("", "\"" + exe + "\" " + options + "\"%1\"");
        }
    }

    public static void Uninstall()
    {
        Registry.CurrentUser.DeleteSubKeyTree(Classes + Shared, false);
        foreach (string parent in Parents())
        {
            Registry.CurrentUser.DeleteSubKeyTree(parent, false);
            // Tidy up the empty keys above it, leaving anything another program uses.
            for (string key = Path.GetDirectoryName(parent); key.Length > Classes.Length; key = Path.GetDirectoryName(key))
            {
                using (var k = Registry.CurrentUser.OpenSubKey(key))
                    if (k != null && (k.SubKeyCount > 0 || k.ValueCount > 0)) break;
                Registry.CurrentUser.DeleteSubKey(key, false);
            }
        }
        SHChangeNotify(0x08000000, 0, IntPtr.Zero, IntPtr.Zero);
    }

    [DllImport("shell32.dll")]
    static extern void SHChangeNotify(int eventId, int flags, IntPtr item1, IntPtr item2);
}

// ---------------------------------------------------------------- passing files to the window that is already open

static class Handoff
{
    public static readonly string Name = "CompressTool-" + Environment.UserName + "-" + Process.GetCurrentProcess().SessionId;

    // Sent as "20\nfile\nfile", or "0 trim\nfile" for the Trim... item.
    public static bool Send(List<string> paths, double size, bool trim)
    {
        try
        {
            using (var pipe = new NamedPipeClientStream(".", Name, PipeDirection.Out))
            {
                pipe.Connect(2000);
                string text = size.ToString(CultureInfo.InvariantCulture) + (trim ? " trim" : "") + "\n" + string.Join("\n", paths);
                byte[] data = Encoding.UTF8.GetBytes(text);
                pipe.Write(data, 0, data.Length);
                pipe.WaitForPipeDrain();
            }
            return true;
        }
        catch (TimeoutException) { return false; }
        catch (IOException) { return false; }
    }

    public static void Listen(Action<List<string>, double, bool> received)
    {
        var thread = new Thread(delegate()
        {
            while (true)
            {
                try
                {
                    using (var pipe = new NamedPipeServerStream(Name, PipeDirection.In, NamedPipeServerStream.MaxAllowedServerInstances))
                    {
                        pipe.WaitForConnection();
                        string[] lines = new StreamReader(pipe, Encoding.UTF8).ReadToEnd().Split('\n');
                        string[] head = lines[0].Split(' ');
                        received(lines.Skip(1).Where(l => l.Length > 0).ToList(), double.Parse(head[0], CultureInfo.InvariantCulture), head.Contains("trim"));
                    }
                }
                catch (IOException) { }
                catch (FormatException) { }
                catch (InvalidOperationException) { return; }   // window is gone
            }
        });
        thread.IsBackground = true;
        thread.Start();
    }
}

// ---------------------------------------------------------------- window

// Shows "20" and "8.5" instead of padding every number to the same decimals.
sealed class SizeBox : NumericUpDown
{
    public Action<bool> Done;   // for the box inside the list: Enter = true, Esc = false

    public SizeBox()
    {
        Minimum = 0.01m;
        Maximum = 100000;
        Value = 20;
        Width = 70;
    }

    protected override bool ProcessDialogKey(Keys key)
    {
        if (Done == null || (key != Keys.Enter && key != Keys.Escape)) return base.ProcessDialogKey(key);
        Done(key == Keys.Enter);
        return true;
    }

    protected override void UpdateEditText()
    {
        base.UpdateEditText();
        ChangingText = true;
        Text = Value.ToString("0.##");
    }
}

sealed class MainForm : Form
{
    readonly List<Job> jobs = new List<Job>();
    readonly SizeBox size = new SizeBox();
    readonly Button start = new Button { Text = "Start", AutoSize = true };
    readonly ListView list = new ListView { View = View.Details, FullRowSelect = true, Dock = DockStyle.Fill, ShowItemToolTips = true, HideSelection = false, HeaderStyle = ColumnHeaderStyle.Nonclickable };
    readonly ProgressBar bar = new ProgressBar { Dock = DockStyle.Fill, Maximum = 1000 };
    readonly Button copy = new Button { Text = "Copy", AutoSize = true, Enabled = false };
    readonly Button show = new Button { Text = "Show in folder", AutoSize = true, Enabled = false };
    readonly Button cancel = new Button { Text = "Close", AutoSize = true };
    readonly Button remove = new Button { Text = "Remove", AutoSize = true, Enabled = false };
    readonly Button trim = new Button { Text = "Trim...", AutoSize = true, Enabled = false };
    readonly List<Job> toTrim = new List<Job>();   // from the Trim... menu item, waiting for their turn
    Job trimming;                                  // its trim window is open
    readonly SizeBox editor = new SizeBox { Visible = false };   // placed over a Target cell while it is being changed
    readonly List<Job> editing = new List<Job>();
    const int TargetColumn = 2, ResultColumn = 3;
    double boxMb = 20;   // last valid number in the "Fit under" box, also while typing
    readonly LinkLabel menuLink = new LinkLabel { AutoSize = true, Anchor = AnchorStyles.Left };
    readonly TableLayoutPanel notice = new TableLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, ColumnCount = 1, Padding = new Padding(8),
        Margin = new Padding(3, 3, 3, 8), BackColor = SystemColors.Info, ForeColor = SystemColors.InfoText };
    readonly System.Windows.Forms.Timer ffmpegCheck = new System.Windows.Forms.Timer { Interval = 1000 };
    bool ready = Ffmpeg.Installed;
    CancellationTokenSource running;   // null when idle
    Job current;

    public MainForm(List<string> paths, double presetMb, bool trimFirst)
    {
        Text = "Compress";
        Icon = new Icon(typeof(Program).Assembly.GetManifestResourceStream("app.ico"));
        Font = SystemFonts.MessageBoxFont;
        AutoScaleDimensions = new SizeF(96, 96);
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(820, ready ? 280 : 450);
        MinimumSize = new Size(660, 240);
        StartPosition = FormStartPosition.CenterScreen;
        AllowDrop = true;

        list.Columns.Add("File", 240);
        list.Columns.Add("Size", 90, HorizontalAlignment.Right);
        list.Columns.Add("Target", 80, HorizontalAlignment.Right);
        list.Columns.Add("Result", 330);
        // Fit after the resize is done; doing it during the resize leaves a stray scrollbar behind.
        list.ClientSizeChanged += delegate { if (IsHandleCreated) BeginInvoke((Action)FitColumns); };

        var top = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, WrapContents = false };
        top.Controls.Add(new Label { Text = "Fit under", AutoSize = true, Anchor = AnchorStyles.Left });
        top.Controls.Add(size);
        top.Controls.Add(new Label { Text = "MB", AutoSize = true, Anchor = AnchorStyles.Left });
        top.Controls.Add(start);

        var buttons = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, WrapContents = false, FlowDirection = FlowDirection.RightToLeft };
        buttons.Controls.Add(cancel);
        buttons.Controls.Add(show);
        buttons.Controls.Add(copy);
        buttons.Controls.Add(remove);
        buttons.Controls.Add(trim);

        var bottom = new TableLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, ColumnCount = 2, Margin = Padding.Empty };
        bottom.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        bottom.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        var presetLink = new LinkLabel { Text = "Edit presets...", AutoSize = true, Anchor = AnchorStyles.Left };
        presetLink.LinkClicked += delegate { EditPresets(); };
        var links = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = Padding.Empty, Anchor = AnchorStyles.Left };
        links.Controls.Add(presetLink);
        links.Controls.Add(menuLink);
        bottom.Controls.Add(links, 0, 0);
        bottom.Controls.Add(buttons, 1, 0);

        var layout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 5, Padding = new Padding(8) };
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        layout.RowStyles.Add(new RowStyle(SizeType.Absolute, 22));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(top, 0, 0);
        layout.Controls.Add(notice, 0, 1);
        layout.Controls.Add(list, 0, 2);
        layout.Controls.Add(bar, 0, 3);
        layout.Controls.Add(bottom, 0, 4);
        Controls.Add(layout);

        if (ready) notice.Visible = false; else AskForFfmpeg();

        menuLink.Visible = paths.Count == 0;   // only when opened directly, not from the menu itself
        UpdateMenuLink();
        menuLink.LinkClicked += delegate
        {
            if (ShellMenu.PointsHere) ShellMenu.Uninstall(); else ShellMenu.TryInstall(this);
            UpdateMenuLink();
        };

        SetUpList();
        size.TextChanged += delegate
        {
            decimal mb;
            if (!decimal.TryParse(size.Text, out mb) || mb < size.Minimum || mb > size.Maximum) return;
            boxMb = (double)mb;
            ShowRows();
        };
        start.Click += delegate { Start(); };
        copy.Click += delegate { CopyOutputs(); };
        show.Click += delegate { ShowInFolder(); };
        cancel.Click += delegate { if (running == null) Close(); else if (ConfirmStop()) Stop(); };
        DragEnter += delegate(object o, DragEventArgs e) { if (e.Data.GetDataPresent(DataFormats.FileDrop)) e.Effect = DragDropEffects.Copy; };
        DragDrop += delegate(object o, DragEventArgs e) { Add((string[])e.Data.GetData(DataFormats.FileDrop), 0, false); };
        FormClosing += delegate(object o, FormClosingEventArgs e)
        {
            // Never hold up a Windows shutdown with a question.
            if (running != null && e.CloseReason != CloseReason.WindowsShutDown && !ConfirmStop()) e.Cancel = true;
            else Stop();
        };

        AcceptButton = start;
        Shown += delegate
        {
            size.Value = Math.Max(size.Minimum, Math.Min(size.Maximum, presetMb > 0 ? (decimal)presetMb : LastSize));
            size.Select(0, 20);   // ready to type a number and press Enter
            size.Focus();
            Add(paths, presetMb, trimFirst);
            Handoff.Listen(delegate(List<string> more, double mb, bool trimMore)
            {
                BeginInvoke((Action)delegate
                {
                    Add(more, mb, trimMore);
                    if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
                    Activate();
                });
            });
        };
        UpdateButtons();
    }

    // Changing and removing files that have not begun yet.
    void SetUpList()
    {
        var menu = new ContextMenuStrip();
        ToolStripItem trimItem = menu.Items.Add("Trim...", null, delegate { TrimSelected(); });
        menu.Items.Add("Change target size...", null, delegate { EditTargets(); });
        menu.Items.Add("Remove from list", null, delegate { RemoveSelected(); });
        menu.Opening += delegate(object o, CancelEventArgs e)
        {
            e.Cancel = SelectedWaiting().Count == 0;
            trimItem.Enabled = CanTrim;
        };
        list.ContextMenuStrip = menu;

        remove.Click += delegate { RemoveSelected(); };
        trim.Click += delegate { TrimSelected(); };
        list.SelectedIndexChanged += delegate { remove.Enabled = SelectedWaiting().Count > 0; trim.Enabled = CanTrim; };
        list.MouseDoubleClick += delegate(object o, MouseEventArgs e) { if (!IsEditableTarget(e.Location)) TrimSelected(); };
        list.KeyDown += delegate(object o, KeyEventArgs e)
        {
            if (e.KeyCode == Keys.Delete) RemoveSelected();
            else if (e.KeyCode == Keys.F2) EditTargets();
        };
        list.MouseClick += delegate(object o, MouseEventArgs e)
        {
            if (e.Button == MouseButtons.Left && ModifierKeys == Keys.None && IsEditableTarget(e.Location)) BeginInvoke((Action)EditTargets);
        };
        list.MouseMove += delegate(object o, MouseEventArgs e) { list.Cursor = IsEditableTarget(e.Location) ? Cursors.Hand : Cursors.Default; };

        list.Controls.Add(editor);
        editor.Done = EndEdit;
        editor.Leave += delegate { EndEdit(true); };
        list.ColumnWidthChanging += delegate { EndEdit(true); };
        Deactivate += delegate { EndEdit(true); };   // a forgotten open box must not hold up the queue
    }

    bool IsWaiting(Job job) { return !job.Finished && !(running != null && job == current); }

    List<Job> SelectedWaiting() { return jobs.Where(j => j.Row.Selected && IsWaiting(j)).ToList(); }

    bool IsEditableTarget(Point point)
    {
        ListViewHitTestInfo hit = list.HitTest(point);
        return hit.Item != null && hit.SubItem != null && hit.Item.SubItems.IndexOf(hit.SubItem) == TargetColumn
            && jobs.Any(j => j.Row == hit.Item && IsWaiting(j));
    }

    void RemoveSelected()
    {
        foreach (Job job in SelectedWaiting())
        {
            jobs.Remove(job);
            list.Items.Remove(job.Row);
        }
        FitColumns();
        UpdateButtons();
    }

    // Opens a size box over the Target cell. It applies to every selected file that is still waiting.
    void EditTargets()
    {
        List<Job> selected = SelectedWaiting();
        if (selected.Count == 0 || editing.Count > 0) return;
        editing.AddRange(selected);

        Job first = selected.FirstOrDefault(j => j.Row.Focused) ?? selected[0];
        first.Row.EnsureVisible();
        Rectangle cell = first.Row.SubItems[TargetColumn].Bounds;
        editor.Value = (decimal)Target(first);
        editor.SetBounds(cell.Left, cell.Top + (cell.Height - editor.Height) / 2, cell.Width, editor.Height);
        editor.Visible = true;
        editor.Select(0, 20);
        editor.Focus();
    }

    void EndEdit(bool save)
    {
        if (editing.Count == 0) return;
        List<Job> changed = editing.ToList();
        double mb = (double)editor.Value;
        editing.Clear();   // first, because hiding the box makes it lose focus and calls this again
        if (save)
            foreach (Job job in changed.Where(j => Target(j) != mb)) job.TargetMb = mb;
        if (editor.ContainsFocus) list.Focus();
        editor.Visible = false;
        RunNext();   // a file does not start while its target is being changed
        UpdateButtons();
    }

    double Target(Job job) { return job.TargetMb > 0 ? job.TargetMb : boxMb; }

    void ShowRows()
    {
        foreach (Job job in jobs)
        {
            bool waiting = IsWaiting(job);
            ListViewItem.ListViewSubItem cell = job.Row.SubItems[TargetColumn];
            string text = Target(job).ToString("0.##") + " MB";
            Color color = waiting ? SystemColors.HotTrack : list.ForeColor;   // link colour while it can be changed
            if (cell.Text != text) cell.Text = text;
            if (cell.ForeColor != color) cell.ForeColor = color;
            if (waiting) SetResult(job, (job.Queued ? "Waiting" : "Press Start") + (job.Trimmed ? ", keeping " + job.TrimText : ""));
        }
    }

    // Explains how to install ffmpeg, then starts by itself as soon as it is there.
    void AskForFfmpeg()
    {
        var command = new TextBox { Text = Ffmpeg.InstallCommand, ReadOnly = true, Width = 290, Anchor = AnchorStyles.Left };
        var copyCommand = new Button { Text = "Copy command", AutoSize = true, ForeColor = SystemColors.ControlText, UseVisualStyleBackColor = true };
        copyCommand.Click += delegate { ToClipboard(copyCommand, delegate { Clipboard.SetText(command.Text); }); };
        var line = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = Padding.Empty };
        line.Controls.Add(command);
        line.Controls.Add(copyCommand);

        var choose = new Button { Text = "Choose ffmpeg.exe...", AutoSize = true, ForeColor = SystemColors.ControlText, UseVisualStyleBackColor = true };
        choose.Click += delegate { ChooseFfmpeg(); };
        var have = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = Padding.Empty };
        have.Controls.Add(new Label { Text = "Already have it?", AutoSize = true, Anchor = AnchorStyles.Left });
        have.Controls.Add(choose);

        const string site = "ffmpeg.org";
        var manual = new LinkLabel { Text = "Or download it from " + site + ", unzip it, and choose its ffmpeg.exe above.", AutoSize = true };
        manual.LinkArea = new LinkArea(manual.Text.IndexOf(site), site.Length);
        manual.LinkClicked += delegate { Process.Start("https://ffmpeg.org/download.html#build-windows"); };

        notice.Controls.Add(new Label { Text = "Compress needs ffmpeg, but could not find it on this PC.", AutoSize = true, Font = new Font(Font, FontStyle.Bold) });
        notice.Controls.Add(have);
        notice.Controls.Add(new Label { Text = "If not, open Command Prompt, paste this line and press Enter:", AutoSize = true, Margin = new Padding(3, 6, 3, 0) });
        notice.Controls.Add(line);
        notice.Controls.Add(manual);
        notice.Controls.Add(new Label { Text = "This window continues by itself once ffmpeg is installed.", AutoSize = true, Margin = new Padding(3, 6, 3, 0) });

        ffmpegCheck.Tick += delegate { ContinueWithFfmpeg(); };
        ffmpegCheck.Start();
    }

    void ContinueWithFfmpeg()
    {
        if (ready || !Ffmpeg.Installed) return;
        ffmpegCheck.Stop();
        ready = true;
        notice.Visible = false;
        RunNext();
        UpdateButtons();
        TrimNext();
    }

    void ChooseFfmpeg()
    {
        using (var dialog = new OpenFileDialog { Title = "Choose ffmpeg.exe", Filter = "ffmpeg.exe|ffmpeg.exe" })
        {
            if (dialog.ShowDialog(this) != DialogResult.OK) return;
            string folder = Path.GetDirectoryName(dialog.FileName);
            string problem = Ffmpeg.Problem(folder);
            if (problem != null) { MessageBox.Show(this, problem, Text); return; }
            Ffmpeg.ChosenFolder = folder;
        }
        ContinueWithFfmpeg();
    }

    // Result takes whatever width the other columns leave.
    void FitColumns()
    {
        int others = list.Columns[0].Width + list.Columns[1].Width + list.Columns[TargetColumn].Width;
        int width = Math.Max(80, list.ClientSize.Width - others);
        if (list.Columns[ResultColumn].Width != width) list.Columns[ResultColumn].Width = width;
    }

    void EditPresets()
    {
        using (var form = new PresetForm(Font))
        {
            if (form.ShowDialog(this) != DialogResult.OK) return;
            Preset.Save(form.Result);
            ShellMenu.Refresh();
        }
    }

    void UpdateMenuLink()
    {
        menuLink.Text = !ShellMenu.Installed ? "Add to right-click menu"
            : ShellMenu.PointsHere ? "Remove from right-click menu" : "Update right-click menu";   // it starts another copy
    }

    // mb > 0 comes from a preset and starts right away; 0 waits for the Start button.
    // With trim, each file (not the files of a folder) opens the trim window in turn.
    void Add(IEnumerable<string> paths, double mb, bool trim)
    {
        foreach (string path in paths)
        {
            List<Job> found;
            try { found = Job.FromPath(path, mb).ToList(); }
            catch (Exception e) { MessageBox.Show(this, e.Message, Text); continue; }
            if (found.Count == 0) MessageBox.Show(this, "No video or audio files directly inside\n" + path, Text);

            foreach (Job job in found)
            {
                string length = "";
                try { length = Encoder.Mb(new FileInfo(job.Path).Length); } catch { }
                job.Row = new ListViewItem(new[] { Path.GetFileName(job.Path), length, "", "" }) { ToolTipText = job.Path, UseItemStyleForSubItems = false };
                job.Queued = mb > 0;
                list.Items.Add(job.Row);
                jobs.Add(job);
                if (trim && !job.FromFolder) toTrim.Add(job);
            }
        }
        FitColumns();   // a long list gains a vertical scrollbar
        if (mb > 0) RunNext();
        UpdateButtons();
        if (toTrim.Count > 0) BeginInvoke((Action)TrimNext);   // after the window has appeared
    }

    bool CanTrim { get { return ready && trimming == null && SelectedWaiting().Count == 1; } }

    void TrimSelected()
    {
        if (CanTrim) Trim(SelectedWaiting()[0]);
    }

    void TrimNext()
    {
        if (trimming != null || !ready) return;
        while (toTrim.Count > 0)
        {
            Job job = toTrim[0];
            toTrim.RemoveAt(0);
            if (jobs.Contains(job) && IsWaiting(job)) { Trim(job); return; }
        }
    }

    void Trim(Job job)
    {
        EndEdit(true);
        trimming = job;   // keeps it from starting meanwhile
        UpdateButtons();
        using (var form = new TrimForm(job, Font))
        {
            if (form.ShowDialog(this) == DialogResult.OK)
            {
                job.TrimStart = form.Start;
                job.TrimEnd = form.End;
                job.TrimFrom = form.From;
                job.TrimLength = form.Length;
            }
        }
        trimming = null;
        if (size.Enabled) size.Focus();   // ready for Enter to start
        RunNext();
        UpdateButtons();
        BeginInvoke((Action)TrimNext);
    }

    // The last size typed in, kept between runs.
    static decimal LastSize
    {
        get
        {
            decimal mb;
            string saved = Registry.GetValue(Program.SettingsKey, "LastSize", null) as string;
            return decimal.TryParse(saved, NumberStyles.Float, CultureInfo.InvariantCulture, out mb) ? mb : 20;
        }
        set { Registry.SetValue(Program.SettingsKey, "LastSize", value.ToString(CultureInfo.InvariantCulture)); }
    }

    void Start()
    {
        LastSize = size.Value;
        boxMb = (double)size.Value;
        foreach (Job job in jobs.Where(j => !j.Finished && !j.Queued))
        {
            job.TargetMb = Target(job);
            job.Queued = true;
        }
        RunNext();
        UpdateButtons();
    }

    void RunNext()
    {
        if (running != null || !ready) return;
        Job job = jobs.FirstOrDefault(j => j.Queued && !j.Finished && !editing.Contains(j) && j != trimming);
        if (job == null) return;

        current = job;
        running = new CancellationTokenSource();
        CancellationToken ct = running.Token;
        job.Row.EnsureVisible();
        UpdateButtons();

        var thread = new Thread(delegate()
        {
            string message;
            try
            {
                Outcome o = Encoder.Run(job, delegate(double p, string text) { Post(delegate { bar.Value = (int)(p * 1000); SetResult(job, text); }); }, ct);
                job.Output = o.Output;
                message = o.Message;
            }
            catch (OperationCanceledException) { message = "Cancelled"; }
            catch (Exception e) { message = e.Message; }
            Post(delegate { Finish(job, message, ct.IsCancellationRequested); });
        });
        thread.Start();   // foreground on purpose: closing the window still lets it delete the partial file
    }

    // Compression carries on while this is open, so answering No loses nothing.
    bool ConfirmStop()
    {
        int waiting = jobs.Count(j => j.Queued && !j.Finished && j != current);
        string text = "Stop compressing " + Path.GetFileName(current.Path) + "?\n\nIt is " + bar.Value / 10 + "% done, and that progress will be lost."
            + (waiting == 0 ? "" : waiting == 1 ? "\nThe file still waiting will be cancelled too." : "\nThe " + waiting + " files still waiting will be cancelled too.");
        return MessageBox.Show(this, text, Text, MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) == DialogResult.Yes;
    }

    void Stop()
    {
        if (running != null) running.Cancel();   // may have finished while the question was open
    }

    void Finish(Job job, string message, bool cancelled)
    {
        job.Finished = true;
        SetResult(job, message);
        if (cancelled)
            foreach (Job other in jobs.Where(j => j.Queued && !j.Finished)) { other.Finished = true; SetResult(other, "Cancelled"); }
        running = null;
        bar.Value = 0;
        copy.Text = "Copy";
        RunNext();
        UpdateButtons();
        if (copy.Enabled && jobs.All(j => j.Finished)) { AcceptButton = copy; copy.Focus(); }
    }

    void SetResult(Job job, string text)
    {
        if (job.Row.SubItems[ResultColumn].Text != text) job.Row.SubItems[ResultColumn].Text = text;
        job.Row.ToolTipText = job.Path + "\n" + text;
    }

    void Post(Action action)
    {
        try { BeginInvoke(action); } catch (InvalidOperationException) { }   // window already closed
    }

    void UpdateButtons()
    {
        ShowRows();
        remove.Enabled = SelectedWaiting().Count > 0;
        trim.Enabled = CanTrim;
        bool unstarted = jobs.Any(j => !j.Finished && !j.Queued);
        size.Enabled = unstarted || jobs.Count == 0;
        start.Enabled = size.Enabled && ready;
        copy.Enabled = show.Enabled = running == null && Outputs().Count > 0;
        cancel.Text = running != null ? "Cancel" : "Close";
        if (unstarted) AcceptButton = start;
    }

    List<string> Outputs()
    {
        return jobs.Where(j => j.Output != null && File.Exists(j.Output)).Select(j => j.Output).ToList();
    }

    void CopyOutputs()
    {
        var files = new StringCollection();
        files.AddRange(Outputs().ToArray());
        if (files.Count == 0) return;
        ToClipboard(copy, delegate { Clipboard.SetFileDropList(files); });
    }

    void ToClipboard(Button button, Action set)
    {
        try { set(); button.Text = "Copied"; }
        catch (ExternalException) { MessageBox.Show(this, "The clipboard is in use by another program. Try again.", Text); }
    }

    void ShowInFolder()
    {
        string last = Outputs().LastOrDefault();
        if (last != null) Process.Start("explorer.exe", "/select,\"" + last + "\"");
    }
}

// ---------------------------------------------------------------- trim window

// ffmpeg hands the trim window pictures as BMP and sound as raw samples, through a pipe.
static class Pipe
{
    public static int ReadFull(Stream s, byte[] buffer, int count)
    {
        int got = 0, n;
        while (got < count && (n = s.Read(buffer, got, count - got)) > 0) got += n;
        return got;
    }

    // One picture from "-f image2pipe -c:v bmp", or null at the end.
    public static Bitmap ReadBmp(Stream s)
    {
        var head = new byte[54];
        if (ReadFull(s, head, 54) < 54 || head[0] != 'B' || head[1] != 'M') return null;
        int size = BitConverter.ToInt32(head, 2), offset = BitConverter.ToInt32(head, 10);
        int width = BitConverter.ToInt32(head, 18), height = BitConverter.ToInt32(head, 22), bits = BitConverter.ToInt16(head, 28);
        if (offset < 54 || size < offset || bits != 24 || width <= 0 || height == 0) return null;
        var data = new byte[size - 54];
        if (ReadFull(s, data, data.Length) < data.Length) return null;

        int rows = Math.Abs(height), stride = (width * 3 + 3) & ~3;
        if (offset - 54 + (long)rows * stride > data.Length) return null;
        var bmp = new Bitmap(width, rows, PixelFormat.Format24bppRgb);
        BitmapData pixels = bmp.LockBits(new Rectangle(0, 0, width, rows), ImageLockMode.WriteOnly, PixelFormat.Format24bppRgb);
        for (int y = 0; y < rows; y++)   // a positive height means the bottom row comes first
            Marshal.Copy(data, offset - 54 + (height > 0 ? rows - 1 - y : y) * stride, pixels.Scan0 + y * pixels.Stride, width * 3);
        bmp.UnlockBits(pixels);
        return bmp;
    }
}

// The picture at one moment. Requests that arrive while one is running replace each other, so dragging never builds a backlog.
sealed class Stills
{
    readonly string path;
    readonly object gate = new object();
    double wanted = -1;
    Size wantedBox;
    bool closed;
    Process running;
    public Action<Bitmap> Ready;   // called on the worker thread

    public Stills(string path)
    {
        this.path = path;
        new Thread(Work) { IsBackground = true }.Start();
    }

    public void Show(double seconds, Size box)
    {
        lock (gate) { wanted = seconds; wantedBox = box; Monitor.Pulse(gate); }
    }

    public void Close()
    {
        Process p;
        lock (gate) { closed = true; p = running; Monitor.Pulse(gate); }
        if (p != null) ThreadPool.QueueUserWorkItem(delegate { Ffmpeg.KillTree(p); });
    }

    void Work()
    {
        while (true)
        {
            double t;
            Size box;
            lock (gate)
            {
                while (wanted < 0 && !closed) Monitor.Wait(gate);
                if (closed) return;
                t = wanted;
                box = wantedBox;
                wanted = -1;
            }
            // Seeking before -i is exact: the picture is the first frame at or after t, the same one a trim there starts with.
            // At the very end there is no frame after t, so take the last one of the file.
            Bitmap b = Grab(Encoder.F("-ss {0:0.######} ", t), "-frames:v 1 ", box) ?? Grab("-sseof -1 ", "", box);
            if (b == null) continue;
            lock (gate) if (closed) { b.Dispose(); return; }
            Ready(b);
        }
    }

    Bitmap Grab(string before, string after, Size box)
    {
        Process p;
        try
        {
            p = Ffmpeg.Open(Encoder.F("{0}-i \"{1}\" -map 0:V:0 {2}-vf \"scale=w={3}:h={4}:force_original_aspect_ratio=decrease\" -f image2pipe -c:v bmp pipe:1",
                before, path, after, box.Width, box.Height));
        }
        catch (Exception) { return null; }
        lock (gate)
        {
            if (closed) { Ffmpeg.KillTree(p); p.Dispose(); return null; }
            running = p;
        }
        Bitmap last = null;
        try
        {
            Bitmap next;
            while ((next = Pipe.ReadBmp(p.StandardOutput.BaseStream)) != null)
            {
                if (last != null) last.Dispose();
                last = next;
            }
            p.WaitForExit();
        }
        catch (Exception) { }
        lock (gate) running = null;
        p.Dispose();
        return last;
    }
}

// 16-bit stereo sound to the default device, through waveOut, which every Windows has.
sealed class Speaker
{
    public const int Rate = 48000;
    const int Count = 6, Bytes = Rate / 10 * 4;   // six buffers of 100 ms
    const int Queued = 0x10;

    [StructLayout(LayoutKind.Sequential)]
    struct Format { public short Tag, Channels; public int SamplesPerSec, BytesPerSec; public short BlockAlign, Bits, Extra; }

    [StructLayout(LayoutKind.Sequential)]
    struct Header { public IntPtr Data; public int Length, Recorded; public IntPtr User; public int Flags, Loops; public IntPtr Next, Reserved; }

    [DllImport("winmm.dll")] static extern int waveOutOpen(out IntPtr device, int id, ref Format format, IntPtr callback, IntPtr instance, int flags);
    [DllImport("winmm.dll")] static extern int waveOutPrepareHeader(IntPtr device, IntPtr header, int size);
    [DllImport("winmm.dll")] static extern int waveOutUnprepareHeader(IntPtr device, IntPtr header, int size);
    [DllImport("winmm.dll")] static extern int waveOutWrite(IntPtr device, IntPtr header, int size);
    [DllImport("winmm.dll")] static extern int waveOutPause(IntPtr device);
    [DllImport("winmm.dll")] static extern int waveOutRestart(IntPtr device);
    [DllImport("winmm.dll")] static extern int waveOutReset(IntPtr device);
    [DllImport("winmm.dll")] static extern int waveOutClose(IntPtr device);

    static readonly int HeaderSize = Marshal.SizeOf(typeof(Header)), FlagsAt = Marshal.OffsetOf(typeof(Header), "Flags").ToInt32();
    readonly IntPtr device;
    readonly IntPtr[] headers = new IntPtr[Count], buffers = new IntPtr[Count];
    readonly object gate = new object();
    volatile bool silenced;
    public volatile bool Ready;   // the first sound is waiting to play, or there is none
    Thread feeder;

    Speaker(IntPtr device)
    {
        this.device = device;
        for (int i = 0; i < Count; i++)
        {
            buffers[i] = Marshal.AllocHGlobal(Bytes);
            headers[i] = Marshal.AllocHGlobal(HeaderSize);
            Marshal.StructureToPtr(new Header(), headers[i], false);
        }
    }

    // Null without a sound device. Starts paused, so the sound can wait for the first picture.
    public static Speaker Open()
    {
        var format = new Format { Tag = 1, Channels = 2, SamplesPerSec = Rate, BytesPerSec = Rate * 4, BlockAlign = 4, Bits = 16 };
        IntPtr device;
        if (waveOutOpen(out device, -1, ref format, IntPtr.Zero, IntPtr.Zero, 0) != 0) return null;
        waveOutPause(device);
        return new Speaker(device);
    }

    public void Start() { lock (gate) if (!silenced) waveOutRestart(device); }

    public void Feed(Stream pcm)
    {
        feeder = new Thread(delegate()
        {
            var chunk = new byte[Bytes];
            try
            {
                for (int i = 0; ; i = (i + 1) % Count)
                {
                    while ((Marshal.ReadInt32(headers[i], FlagsAt) & Queued) != 0)
                    {
                        if (silenced) return;
                        Thread.Sleep(5);
                    }
                    int n = Pipe.ReadFull(pcm, chunk, Bytes);
                    if (n <= 0) return;
                    lock (gate)
                    {
                        if (silenced) return;
                        waveOutUnprepareHeader(device, headers[i], HeaderSize);
                        Marshal.Copy(chunk, 0, buffers[i], n);
                        Marshal.StructureToPtr(new Header { Data = buffers[i], Length = n }, headers[i], false);
                        waveOutPrepareHeader(device, headers[i], HeaderSize);
                        waveOutWrite(device, headers[i], HeaderSize);
                    }
                    Ready = true;
                }
            }
            catch (Exception) { }
            finally { Ready = true; }
        }) { IsBackground = true };
        feeder.Start();
    }

    // Quiet at once. Close frees everything, after the ffmpeg feeding it has been stopped.
    public void Silence()
    {
        lock (gate) { silenced = true; waveOutReset(device); }
    }

    public void Close()
    {
        Silence();
        if (feeder != null && !feeder.Join(3000)) return;   // still stuck reading: better to leave the memory than free it under it
        for (int i = 0; i < Count; i++)
        {
            waveOutUnprepareHeader(device, headers[i], HeaderSize);
            Marshal.FreeHGlobal(headers[i]);
            Marshal.FreeHGlobal(buffers[i]);
        }
        waveOutClose(device);
    }
}

// Plays part of a file in the trim window: pictures from one ffmpeg, sound from another, both following one stopwatch.
sealed class Playback
{
    public readonly double First, Length;   // Length: from the first frame to where the sound stops
    public double ShownAt { get; private set; }   // the time of the picture last handed out
    readonly double fps;
    readonly Queue<Bitmap> frames = new Queue<Bitmap>();
    int taken;
    bool videoEnded, stopped;
    readonly Process video, sound;
    readonly Speaker speaker;
    readonly Stopwatch clock = new Stopwatch(), waiting = Stopwatch.StartNew();

    // Plays from the frame at first until the time until. half: half a frame, so rounding cannot pick a neighbouring frame.
    public Playback(string path, MediaInfo m, double first, double until, double half, Size box)
    {
        First = ShownAt = first;
        Length = until - first;
        double from = Math.Max(0, first - half);
        string input = Encoder.F("-ss {0:0.######} -t {1:0.######} -i \"{2}\" ", from, until - from, path);
        try
        {
            if (m.HasVideo)
            {
                fps = m.Fps;
                while (fps > 31) fps /= 2;   // 60 fps plays at 30: smooth enough, and half the work
                video = Ffmpeg.Open(input + Encoder.F("-map 0:V:0 -vf \"fps={0:0.######},scale=w={1}:h={2}:force_original_aspect_ratio=decrease\" -f image2pipe -c:v bmp pipe:1",
                    fps, box.Width, box.Height));
                new Thread(ReadFrames) { IsBackground = true }.Start();
            }
            if (m.Tracks.Count > 0)
            {
                speaker = Speaker.Open();
                if (speaker != null)
                {
                    sound = Ffmpeg.Open(input + "-map 0:a:0 -ac 2 -ar " + Speaker.Rate + " -f s16le pipe:1");
                    speaker.Feed(sound.StandardOutput.BaseStream);
                }
            }
        }
        catch (Exception) { Stop(); throw; }
    }

    public bool Started { get { return clock.IsRunning; } }
    public double Now { get { return clock.Elapsed.TotalSeconds; } }

    // Picture and sound start together, once both have something (or after a few seconds, with whatever there is).
    public void StartWhenReady()
    {
        if (clock.IsRunning) return;
        bool ready;
        lock (frames) ready = (video == null || frames.Count > 0 || videoEnded) && (speaker == null || speaker.Ready);
        if (!ready && waiting.Elapsed.TotalSeconds < 3) return;
        clock.Start();
        if (speaker != null) speaker.Start();
    }

    // The newest picture that is due, or null to keep the one on screen.
    public Bitmap Frame()
    {
        Bitmap due = null;
        double now = Now;
        lock (frames)
        {
            while (frames.Count > 0 && taken / fps <= now)
            {
                if (due != null) due.Dispose();
                due = frames.Dequeue();
                ShownAt = First + taken / fps;
                taken++;
            }
            Monitor.PulseAll(frames);
        }
        return due;
    }

    void ReadFrames()
    {
        try
        {
            Bitmap b;
            while ((b = Pipe.ReadBmp(video.StandardOutput.BaseStream)) != null)
            {
                lock (frames)
                {
                    while (frames.Count >= 8 && !stopped) Monitor.Wait(frames);
                    if (stopped) { b.Dispose(); return; }
                    frames.Enqueue(b);
                }
            }
        }
        catch (Exception) { }
        finally { lock (frames) videoEnded = true; }
    }

    public void Stop()
    {
        lock (frames) { stopped = true; Monitor.PulseAll(frames); }
        if (speaker != null) speaker.Silence();
        ThreadPool.QueueUserWorkItem(delegate
        {
            foreach (Process p in new[] { video, sound })
                if (p != null) { Ffmpeg.KillTree(p); p.Dispose(); }
            if (speaker != null) speaker.Close();
            lock (frames) while (frames.Count > 0) frames.Dequeue().Dispose();
        });
    }
}

// The timeline: handles around the part to keep, the sound's loudness behind it, and a red line where the picture is from.
sealed class TrimBar : Control
{
    public double Duration = 1, Start, End = 1, Position;
    public float[] Loudness;              // peaks, filled in while the sound is read
    public Action<int, double> Dragged;   // 0: start handle, 1: end handle, 2: the red line
    int dragging = -1, grabbedAt;

    static readonly Color Accent = Color.FromArgb(0, 120, 215), Line = Color.FromArgb(220, 40, 40);

    public TrimBar()
    {
        SetStyle(ControlStyles.OptimizedDoubleBuffer | ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.ResizeRedraw, true);
    }

    int Grip { get { return Math.Max(8, Font.Height * 2 / 3); } }
    Rectangle Track { get { return new Rectangle(Grip, 0, Math.Max(1, Width - 2 * Grip), Height); } }
    int X(double t) { Rectangle r = Track; return r.Left + (int)Math.Round(t / Duration * r.Width); }
    double Time(int x) { Rectangle r = Track; return Math.Max(0, Math.Min(Duration, (double)(x - r.Left) / r.Width * Duration)); }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        g.Clear(BackColor);
        Rectangle r = Track;
        using (var outside = new SolidBrush(Color.FromArgb(222, 222, 222))) g.FillRectangle(outside, r);
        if (!Enabled) return;

        int xs = X(Start), xe = X(End), border = Math.Max(2, Grip / 4);
        g.FillRectangle(Brushes.White, xs, r.Top, xe - xs, r.Height);

        float[] peaks = Loudness;
        if (peaks != null)
        {
            float middle = r.Top + r.Height / 2f, room = (r.Height - 2 * border - 4) / 2f;
            using (Pen kept = new Pen(Color.FromArgb(110, 140, 185)), cut = new Pen(Color.FromArgb(175, 175, 175)))
                for (int x = r.Left; x < r.Right; x++)
                {
                    int from = (int)((long)(x - r.Left) * peaks.Length / r.Width);
                    int to = Math.Max(from + 1, (int)((long)(x + 1 - r.Left) * peaks.Length / r.Width));
                    float peak = 0;
                    for (int i = from; i < to && i < peaks.Length; i++) peak = Math.Max(peak, peaks[i]);
                    float h = (float)Math.Sqrt(peak) * room;   // square root, so quiet parts still show
                    if (h >= 0.5f) g.DrawLine(x >= xs && x < xe ? kept : cut, x, middle - h, x, middle + h);
                }
        }

        // A frame around the kept part, thick where the handles are.
        using (var accent = new SolidBrush(Accent))
        {
            g.FillRectangle(accent, xs - Grip, r.Top, Grip, r.Height);
            g.FillRectangle(accent, xe, r.Top, Grip, r.Height);
            g.FillRectangle(accent, xs, r.Top, xe - xs, border);
            g.FillRectangle(accent, xs, r.Bottom - border, xe - xs, border);
        }
        int top = r.Top + r.Height * 3 / 8, bottom = r.Bottom - r.Height * 3 / 8;
        using (var grip = new Pen(Color.White, Math.Max(1, Grip / 5)))
        {
            g.DrawLine(grip, xs - Grip / 2, top, xs - Grip / 2, bottom);
            g.DrawLine(grip, xe + Grip / 2, top, xe + Grip / 2, bottom);
        }
        using (var line = new SolidBrush(Line)) g.FillRectangle(line, X(Position) - 1, r.Top, 2, r.Height);
    }

    // 0: start handle, 1: end handle, 2: neither.
    int Hit(int x)
    {
        int xs = X(Start), xe = X(End);
        bool onStart = x >= xs - Grip - 2 && x <= xs + 3, onEnd = x >= xe - 3 && x <= xe + Grip + 2;
        if (onStart && onEnd) return x < (xs + xe) / 2 ? 0 : 1;
        return onStart ? 0 : onEnd ? 1 : 2;
    }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        base.OnMouseDown(e);
        if (e.Button != MouseButtons.Left || !Enabled) return;
        dragging = Hit(e.X);
        grabbedAt = dragging == 0 ? e.X - X(Start) : dragging == 1 ? e.X - X(End) : 0;   // a handle does not jump under the mouse
        Capture = true;
        Drag(e.X);
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        base.OnMouseMove(e);
        if (dragging >= 0) Drag(e.X);
        else Cursor = Enabled && Hit(e.X) < 2 ? Cursors.SizeWE : Cursors.Default;
    }

    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        dragging = -1;
        Capture = false;
    }

    protected override void OnMouseCaptureChanged(EventArgs e)
    {
        base.OnMouseCaptureChanged(e);
        dragging = -1;
    }

    void Drag(int x)
    {
        if (Dragged != null) Dragged(dragging, Time(x - grabbedAt));
    }
}

// Choose the part of a file to keep. The pictures come from ffmpeg, so it shows anything ffmpeg can read.
sealed class TrimForm : Form
{
    public double Start, End, From, Length;   // the result, as in Job. Length 0: the whole file

    const double Shortest = 0.1;
    readonly string path;
    MediaInfo media;
    double duration, frame, step, position, start, end;   // frame: one frame's length, 0 for audio
    readonly PictureBox picture = new PictureBox { Dock = DockStyle.Fill, SizeMode = PictureBoxSizeMode.Zoom, BackColor = Color.Black, Margin = Padding.Empty };
    readonly TrimBar bar = new TrimBar { Dock = DockStyle.Fill, Margin = new Padding(0, 6, 0, 6), Enabled = false };
    readonly Button play = new Button { Text = "Play", AutoSize = true, Enabled = false };
    readonly Button setStart = new Button { Text = "Start here", AutoSize = true, Enabled = false };
    readonly Button setEnd = new Button { Text = "End here", AutoSize = true, Enabled = false };
    readonly Button all = new Button { Text = "Keep all", AutoSize = true, Enabled = false };
    readonly Button ok = new Button { Text = "OK", AutoSize = true, Enabled = false };
    readonly Button cancel = new Button { Text = "Cancel", AutoSize = true, DialogResult = DialogResult.Cancel };
    readonly Label at = new Label { Text = "Reading...", AutoSize = true, Anchor = AnchorStyles.Left };
    readonly Label keep = new Label { AutoSize = true, Anchor = AnchorStyles.Left };
    readonly Label hint = new Label { AutoSize = true, ForeColor = SystemColors.GrayText, Margin = new Padding(3, 2, 3, 8) };
    readonly TableLayoutPanel layout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 5, Padding = new Padding(8) };
    readonly System.Windows.Forms.Timer tick = new System.Windows.Forms.Timer { Interval = 15 };
    readonly CancellationTokenSource closing = new CancellationTokenSource();
    readonly object gate = new object();
    Stills stills;
    Playback playing;
    Process loudness;
    FormWindowState shownState;

    public TrimForm(Job job, Font font)
    {
        path = job.Path;
        Text = "Trim - " + Path.GetFileName(path);
        Font = font;
        AutoScaleDimensions = new SizeF(96, 96);
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(800, 580);
        MinimumSize = new Size(600, 360);
        StartPosition = FormStartPosition.CenterParent;
        ShowIcon = ShowInTaskbar = MinimizeBox = false;

        play.MinimumSize = new Size(80, 0);   // "Play" and "Pause" take the same room
        var tips = new ToolTip();
        tips.SetToolTip(play, "Space, or click the picture");
        tips.SetToolTip(setStart, "Start where the red line is (I)");
        tips.SetToolTip(setEnd, "End where the red line is (O)");
        tips.SetToolTip(bar, "Drag the blue handles to choose the part to keep. Click anywhere else to see that moment.");

        var controls = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, WrapContents = false, Margin = Padding.Empty };
        controls.Controls.AddRange(new Control[] { play, setStart, setEnd, at });
        hint.Text = Hint("one frame");
        var buttons = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = Padding.Empty, Anchor = AnchorStyles.Right };
        buttons.Controls.AddRange(new Control[] { all, ok, cancel });
        var bottom = new TableLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, ColumnCount = 2, Margin = Padding.Empty };
        bottom.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        bottom.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        bottom.Controls.Add(keep, 0, 0);
        bottom.Controls.Add(buttons, 1, 0);

        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        layout.RowStyles.Add(new RowStyle(SizeType.Absolute, 64));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(picture, 0, 0);
        layout.Controls.Add(bar, 0, 1);
        layout.Controls.Add(controls, 0, 2);
        layout.Controls.Add(hint, 0, 3);
        layout.Controls.Add(bottom, 0, 4);
        Controls.Add(layout);

        AcceptButton = ok;
        CancelButton = cancel;
        ok.Click += delegate { Accept(); };
        all.Click += delegate { start = 0; end = duration; UpdateView(); };
        play.Click += delegate { TogglePlay(); };
        picture.Click += delegate { if (media != null) TogglePlay(); };
        setStart.Click += delegate { SetStart(); };
        setEnd.Click += delegate { SetEnd(); };
        bar.Dragged = Dragged;
        tick.Tick += delegate { Tick(); };
        ResizeEnd += delegate { ShowStill(); };   // a sharper picture for the new size
        SizeChanged += delegate { if (WindowState != shownState) { shownState = WindowState; ShowStill(); } };
        Shown += delegate { shownState = WindowState; Read(job); };
        FormClosed += delegate { CleanUp(); };
    }

    static string Hint(string step)
    {
        return "Space: play or pause.  \u2190 \u2192: " + step + " (with Shift: one second).  I and O: start and end at the red line.";
    }

    void Read(Job job)
    {
        CancellationToken ct = closing.Token;
        new Thread(delegate()
        {
            try
            {
                MediaInfo m = MediaInfo.Probe(path, ct);
                Post(delegate { Begin(m, job); });
            }
            catch (OperationCanceledException) { }
            catch (Exception e)
            {
                Post(delegate { MessageBox.Show(this, e.Message, Text); Close(); });
            }
        }) { IsBackground = true }.Start();
    }

    void Begin(MediaInfo m, Job job)
    {
        media = m;
        duration = m.Duration;
        frame = m.HasVideo ? 1 / m.Fps : 0;
        step = m.HasVideo ? frame : 0.05;
        start = job.Trimmed ? Math.Min(job.TrimStart, duration) : 0;
        end = job.Trimmed ? Math.Min(Math.Max(job.TrimEnd, start), duration) : duration;
        position = start;
        bar.Duration = Math.Max(duration, 0.001);
        foreach (Control c in new Control[] { bar, play, setStart, setEnd, ok }) c.Enabled = true;

        if (m.HasVideo)
        {
            stills = new Stills(path);
            stills.Ready = delegate(Bitmap b) { Post(delegate { if (playing == null) ShowPicture(b); else b.Dispose(); }); };
            ShowStill();
        }
        else
        {
            // Only sound: the loudness takes the picture's place.
            hint.Text = Hint("a twentieth of a second");
            int taller = picture.Height - bar.Height;
            picture.Visible = false;
            layout.RowStyles[0] = new RowStyle(SizeType.Absolute, 0);
            layout.RowStyles[1] = new RowStyle(SizeType.Percent, 100);
            MinimumSize = new Size(MinimumSize.Width, 0);
            if (WindowState == FormWindowState.Normal && taller > 0)
            {
                Height -= taller;
                Top += taller / 2;
            }
            MinimumSize = new Size(MinimumSize.Width, Height - bar.Height / 2);
        }
        if (m.Tracks.Count > 0) ReadLoudness();
        ok.Focus();
        UpdateView();
    }

    // On video every time is a frame's time, and ffmpeg is asked for half a frame earlier or later than that.
    // So rounding can never pick the next frame: what the window shows is exactly what is kept.
    double Snap(double t)
    {
        t = Math.Max(0, Math.Min(duration, t));
        return frame > 0 ? Math.Min(duration, Math.Round(t / frame) * frame) : t;
    }

    double Half { get { return frame / 2; } }
    double CutEnd { get { return end + Half; } }   // the end handle's frame is kept
    double Kept { get { return Math.Min(end + frame, duration) - start; } }
    bool Whole { get { return start < Math.Max(Half, 0.0005) && end >= duration - Math.Max(frame * 1.5, 0.0005); } }

    void UpdateView()
    {
        if (media == null) return;
        bar.Start = start;
        bar.End = end;
        bar.Position = position;
        bar.Invalidate();
        at.Text = Encoder.Clock(position) + " / " + Encoder.Clock(duration);
        keep.Text = Whole ? "Keeping all of it" : "Keeping " + Encoder.Clock(start) + " to " + Encoder.Clock(end) + ", " + Encoder.Clock(Kept) + " long";
        all.Enabled = !Whole;
    }

    Size Box()
    {
        Size s = picture.ClientSize;
        double k = Math.Min(1, Math.Min(1280.0 / Math.Max(1, s.Width), 720.0 / Math.Max(1, s.Height)));
        return new Size(Math.Max(64, (int)(s.Width * k)), Math.Max(36, (int)(s.Height * k)));
    }

    void ShowStill()
    {
        if (stills != null && playing == null) stills.Show(Math.Max(0, position - Half), Box());
    }

    void ShowPicture(Bitmap b)
    {
        if (IsDisposed) { b.Dispose(); return; }
        Image old = picture.Image;
        picture.Image = b;
        if (old != null) old.Dispose();
    }

    void Dragged(int what, double t)
    {
        StopPlaying();
        if (what == 0) position = start = Snap(Math.Min(t, end - Shortest));
        else if (what == 1) position = end = Snap(Math.Max(t, start + Shortest));
        else position = Snap(t);
        ShowStill();
        UpdateView();
    }

    void Seek(double t)
    {
        StopPlaying();
        position = Snap(t);
        ShowStill();
        UpdateView();
    }

    // Also while playing: press I when the good part begins.
    void SetStart()
    {
        if (position > end - Shortest) end = duration;
        start = Snap(Math.Min(position, end - Shortest));
        UpdateView();
    }

    void SetEnd()
    {
        StopPlaying();
        if (position < start + Shortest) start = 0;
        end = Snap(Math.Max(position, start + Shortest));
        position = end;
        ShowStill();
        UpdateView();
    }

    void TogglePlay()
    {
        if (playing != null) { StopPlaying(); return; }
        if (position < start - 0.0005 || position > end - Math.Max(frame, 0.05)) position = start;   // at the end: from the start again
        try { playing = new Playback(path, media, position, CutEnd, Half, Box()); }
        catch (Exception e) { MessageBox.Show(this, e.Message, Text); return; }
        play.Text = "Pause";
        tick.Start();
        UpdateView();
    }

    void Tick()
    {
        if (playing == null) { tick.Stop(); return; }
        playing.StartWhenReady();
        if (!playing.Started) return;
        Bitmap b = playing.Frame();
        if (b != null) ShowPicture(b);
        if (playing.Now >= playing.Length)
        {
            StopPlaying();
            position = end;
        }
        else if (frame == 0) position = playing.First + playing.Now;
        else if (b != null) position = Snap(playing.ShownAt);   // pausing leaves the line on the frame in view
        UpdateView();
    }

    void StopPlaying()
    {
        if (playing == null) return;
        playing.Stop();
        playing = null;
        tick.Stop();
        play.Text = "Play";
    }

    protected override bool ProcessCmdKey(ref Message msg, Keys keys)
    {
        if (media != null)
            switch (keys)
            {
                case Keys.Space: TogglePlay(); return true;
                case Keys.Left: Seek(position - step); return true;
                case Keys.Right: Seek(position + step); return true;
                case Keys.Shift | Keys.Left: Seek(position - 1); return true;
                case Keys.Shift | Keys.Right: Seek(position + 1); return true;
                case Keys.Home: Seek(start); return true;
                case Keys.End: Seek(end); return true;
                case Keys.I: SetStart(); return true;
                case Keys.O: SetEnd(); return true;
                case Keys.Enter: if (ActiveControl != cancel) { Accept(); return true; } break;
            }
        return base.ProcessCmdKey(ref msg, keys);
    }

    void Accept()
    {
        if (media == null) return;
        StopPlaying();
        bool whole = Whole;
        Start = start;
        End = end;
        From = Math.Max(0, start - Half);
        Length = whole ? 0 : CutEnd - From;
        DialogResult = DialogResult.OK;
    }

    // Peaks of the first audio track, read at a low rate. The timeline fills in as it goes.
    void ReadLoudness()
    {
        const int Rate = 8000;
        var peaks = new float[2000];
        bar.Loudness = peaks;
        double total = Math.Max(1, duration * Rate);
        new Thread(delegate()
        {
            try
            {
                Process p = Ffmpeg.Open(Encoder.F("-i \"{0}\" -map 0:a:0 -ac 1 -ar {1} -f s16le pipe:1", path, Rate));
                lock (gate)
                {
                    if (closing.IsCancellationRequested) { Ffmpeg.KillTree(p); return; }
                    loudness = p;
                }
                var chunk = new byte[Rate / 4 * 2];
                var shown = Stopwatch.StartNew();
                long sample = 0;
                int n;
                while ((n = Pipe.ReadFull(p.StandardOutput.BaseStream, chunk, chunk.Length)) > 0)
                {
                    for (int i = 0; i + 1 < n; i += 2, sample++)
                    {
                        int column = (int)Math.Min(peaks.Length - 1, sample * peaks.Length / total);
                        int v = (short)(chunk[i] | chunk[i + 1] << 8);
                        float level = Math.Abs(v) / 32768f;
                        if (level > peaks[column]) peaks[column] = level;
                    }
                    if (shown.ElapsedMilliseconds > 300) { shown.Restart(); Post(delegate { bar.Invalidate(); }); }
                }
                Post(delegate { bar.Invalidate(); });
            }
            catch (Exception) { }
        }) { IsBackground = true }.Start();
    }

    void Post(Action action)
    {
        try { if (!IsDisposed) BeginInvoke(action); } catch (InvalidOperationException) { }
    }

    void CleanUp()
    {
        closing.Cancel();
        StopPlaying();
        tick.Dispose();
        if (stills != null) stills.Close();
        Process p;
        lock (gate) p = loudness;
        if (p != null) ThreadPool.QueueUserWorkItem(delegate { Ffmpeg.KillTree(p); });
        if (picture.Image != null) picture.Image.Dispose();
    }
}
