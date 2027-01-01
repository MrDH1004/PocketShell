using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using System.Text.Json;
using Pkshell.Core.Screen;
using Xunit;

namespace Pkshell.Tests;

/// <summary>Never the PC's own saver, desktop or input: a fake saver, and a hidden desktop made here with a window of this test.</summary>
public sealed class ScreenSaverTests
{
    private sealed class FakeSaver : IScreenSaver
    {
        public volatile bool On, Password, Stuck;
        public int Ends;
        public readonly ManualResetEventSlim MayEnd = new(true);
        public bool Running => On;
        public bool Secure => Password;
        public SaverEnd End()
        {
            Interlocked.Increment(ref Ends);
            MayEnd.Wait(5000);
            if (Password) return SaverEnd.Secure;
            if (Stuck) return SaverEnd.Failed;
            On = false;
            return SaverEnd.Ended;
        }
    }

    private sealed class NoInput : IInputSink
    {
        public int Events;
        public (int X, int Y, int Width, int Height) VirtualScreen() => (0, 0, 1920, 1080);
        public int Send(IReadOnlyList<InputEvent> events) { Events += events.Count; return events.Count; }
        public bool Blocked(int? x, int? y) => false;
        public RemoteFocus Focus() => new(false);
    }

    private sealed class Rig
    {
        public readonly FakeSaver Saver = new();
        public readonly NoInput Sink = new();
        public readonly SemaphoreSlim Gone = new(0);
        public long Now = 1000;
        public bool Locked;
        public readonly BlockingCollection<JsonElement> Inbox = new();
        public readonly RemoteControl Control;

        public Rig(bool allowed = true, Func<string, bool>? active = null) => Control = new RemoteControl(Sink, () => new MonitorInfo(0, "m", 0, 0, 1920, 1080, true, 1),
            () => Locked, allowed, clockMs: () => Now, deviceActive: active, saver: Saver, saverGone: () => Gone.Release());

        public RemoteClient Client(string who) => new(who, json => Inbox.Add(JsonDocument.Parse(json).RootElement.Clone()));
        public void Send(RemoteClient c, string json) => Control.Handle(c, JsonDocument.Parse(json).RootElement);
        public JsonElement Next(string type)
        {
            while (Inbox.TryTake(out var m, 5000))
                if (m.GetProperty("type").GetString() == type) return m;
            throw new Xunit.Sdk.XunitException($"no {type} message");
        }
    }

    private const string On = """{"type":"control","on":true}""", Click = """{"type":"mouse","action":"click","x":0.5,"y":0.5}""",
        Button = """{"type":"saver"}""";

    [Fact]
    public void TakingControlEndsIt()
    {
        var r = new Rig { Saver = { On = true } };
        r.Send(r.Client("a"), On);
        Assert.Contains("saver", r.Next("control").GetProperty("features").EnumerateArray().Select(x => x.GetString()));
        Assert.True(r.Gone.Wait(5000));
        Assert.False(r.Saver.On);
        Assert.Equal(0, r.Sink.Events);
    }

    [Theory]
    [InlineData(Click)]
    [InlineData("""{"type":"mouse","action":"wheel","x":0.5,"y":0.5,"dy":120}""")]
    [InlineData("""{"type":"key","vk":13}""")]
    [InlineData("""{"type":"text","text":"a"}""")]
    public void WhatEndsItDoesNotReachTheDesktop(string input)
    {
        var r = new Rig();
        var c = r.Client("a");
        r.Send(c, On);
        r.Saver.On = true; // starts while someone controls
        r.Saver.MayEnd.Reset();
        r.Send(c, input);
        r.Send(c, input); // still closing
        r.Saver.MayEnd.Set();
        Assert.True(r.Gone.Wait(5000));
        r.Send(c, input); // the second tap of a double tap
        Assert.Equal(0, r.Sink.Events);
        Assert.Equal(1, r.Saver.Ends);
        r.Now += 500;
        r.Send(c, input);
        Assert.NotEqual(0, r.Sink.Events);
    }

    [Fact]
    public void OnlyWatching()
    {
        var r = new Rig { Saver = { On = true } };
        var c = r.Client("a");
        r.Send(c, Click); // a viewer's input does nothing at all
        Assert.Equal(0, r.Saver.Ends);
        r.Send(c, Button);
        Assert.True(r.Gone.Wait(5000));
        Assert.Null(r.Control.Controller); // it did not take control
        Assert.Equal(0, r.Sink.Events);
    }

    [Fact]
    public void WhoMayNotControlMayNotEndIt()
    {
        var off = new Rig(allowed: false) { Saver = { On = true } };
        var c = off.Client("a");
        off.Send(c, On);
        off.Send(c, Button);
        Assert.Equal("screensaver", off.Next("state").GetProperty("state").GetString());
        Assert.Equal(0, off.Saver.Ends);

        var gone = new Rig(active: _ => false) { Saver = { On = true } };
        gone.Send(gone.Client("a"), Button);
        Assert.Equal(0, gone.Saver.Ends);

        var busy = new Rig();
        busy.Send(busy.Client("a"), On);
        busy.Saver.On = true;
        busy.Send(busy.Client("b"), Button);
        Assert.Contains("다른 기기", busy.Next("notice").GetProperty("message").GetString());
        Assert.Equal(0, busy.Saver.Ends);

        var locked = new Rig { Locked = true, Saver = { On = true } };
        locked.Send(locked.Client("a"), On);
        locked.Send(locked.Client("a"), Button);
        Assert.Equal(0, locked.Saver.Ends);
    }

    [Fact]
    public void APasswordMeansLocked()
    {
        var r = new Rig { Saver = { On = true, Password = true } };
        r.Send(r.Client("a"), On);
        Assert.Equal("locked", r.Next("state").GetProperty("state").GetString());
        Assert.True(r.Saver.On);
    }

    [Fact]
    public void OneThatStaysIsReported()
    {
        var r = new Rig { Saver = { On = true, Stuck = true } };
        r.Send(r.Client("a"), On);
        Assert.Equal("screensaver", r.Next("state").GetProperty("state").GetString());
        Assert.Contains("못함", r.Next("notice").GetProperty("message").GetString());
    }

    // ---- the real closing code, on a desktop nobody sees

    private sealed class HiddenWindow : IDisposable
    {
        public readonly string Desktop = "pkshell-test-" + Guid.NewGuid().ToString("N");
        private readonly Thread _thread;
        private volatile bool _stop;
        public volatile bool Open;

        public HiddenWindow()
        {
            using var ready = new ManualResetEventSlim();
            string? error = null;
            _thread = new Thread(() =>
            {
                var d = CreateDesktopW(Desktop, IntPtr.Zero, IntPtr.Zero, 0, 0x0002 | 0x0001 | 0x0080 | 0x0040, IntPtr.Zero);
                if (d == IntPtr.Zero || !SetThreadDesktop(d)) error = $"desktop: {Marshal.GetLastWin32Error()}";
                else
                {
                    var w = CreateWindowExW(0, "STATIC", "test", 0x10CF0000 /* WS_OVERLAPPEDWINDOW | WS_VISIBLE */, 0, 0, 200, 100, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero);
                    if (w == IntPtr.Zero) error = $"window: {Marshal.GetLastWin32Error()}";
                    Open = w != IntPtr.Zero;
                    ready.Set();
                    while (!_stop && Open)
                    {
                        while (PeekMessageW(out var m, IntPtr.Zero, 0, 0, 1)) DispatchMessageW(ref m);
                        Open = IsWindow(w);
                        Thread.Sleep(5);
                    }
                    if (Open) DestroyWindow(w);
                }
                ready.Set();
            }) { IsBackground = true };
            _thread.Start();
            ready.Wait(5000);
            Assert.Null(error);
        }

        public void Dispose() { _stop = true; _thread.Join(5000); }

        [StructLayout(LayoutKind.Sequential)]
        private struct Msg { public IntPtr Hwnd; public uint Message; public IntPtr W, L; public uint Time; public int X, Y; public uint Private; }
        [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr CreateDesktopW(string name, IntPtr device, IntPtr mode, uint flags, uint access, IntPtr security);
        [DllImport("user32.dll", SetLastError = true)] private static extern bool SetThreadDesktop(IntPtr d);
        [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr CreateWindowExW(uint ex, string cls, string name, uint style, int x, int y, int w, int h, IntPtr parent, IntPtr menu, IntPtr inst, IntPtr param);
        [DllImport("user32.dll")] private static extern bool PeekMessageW(out Msg m, IntPtr hwnd, uint min, uint max, uint remove);
        [DllImport("user32.dll")] private static extern IntPtr DispatchMessageW(ref Msg m);
        [DllImport("user32.dll")] private static extern bool IsWindow(IntPtr hwnd);
        [DllImport("user32.dll")] private static extern bool DestroyWindow(IntPtr hwnd);
    }

    private static Win32ScreenSaver On_(HiddenWindow w, string program, bool secure = false) =>
        new(w.Desktop, _ => program, () => w.Open, () => secure, TimeSpan.FromSeconds(2));

    [Fact]
    public void ClosesTheSaversWindowOnItsOwnDesktop()
    {
        using var w = new HiddenWindow();
        Assert.Equal(SaverEnd.Ended, On_(w, @"C:\Windows\System32\ssText3d.scr").End());
        Assert.False(w.Open);
        Assert.Equal(SaverEnd.NotRunning, On_(w, "x.scr").End());
    }

    [Fact]
    public void LeavesOtherProgramsAndPasswordsAlone()
    {
        using var w = new HiddenWindow();
        Assert.Equal(SaverEnd.Failed, On_(w, @"C:\Windows\System32\LogonUI.exe").End());
        Assert.Equal(SaverEnd.Secure, On_(w, "x.scr", secure: true).End());
        Assert.True(w.Open);
    }

    [Fact]
    public void NoSuchDesktopClosesNothing()
    {
        // No .scr window of this PC is looked at: the program lookup says no to every one.
        var s = new Win32ScreenSaver("pkshell-test-none", _ => null, () => true, () => false, TimeSpan.FromMilliseconds(100));
        Assert.Equal(SaverEnd.Failed, s.End());
    }
}
