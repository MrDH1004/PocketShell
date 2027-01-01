using System.Collections.Concurrent;
using System.Text.Json;
using Pkshell.Core.Screen;

namespace Pkshell.Tests;

/// <summary>Remote control logic against a recording sink: nothing here injects real input.</summary>
public class RemoteControlTests
{
    private sealed class FakeSink : IInputSink
    {
        public readonly List<InputEvent> Events = new();
        public (int X, int Y, int Width, int Height) Screen = (0, 0, 1920, 1080);
        public bool IsBlocked;
        public bool? Editable = true;
        /// <summary>Events accepted per Send before it "fails" (null = all).</summary>
        public int? Accept;

        public (int X, int Y, int Width, int Height) VirtualScreen() => Screen;

        public int Send(IReadOnlyList<InputEvent> events)
        {
            lock (Events)
            {
                int n = Math.Min(events.Count, Accept ?? events.Count);
                Events.AddRange(events.Take(n));
                return n;
            }
        }

        public bool Blocked(int? x, int? y) => IsBlocked;
        public PixelRect? Caret, Field;
        public RemoteFocus Focus() => new(Editable, Caret, Field);
    }

    /// <summary>Never the PC's own clipboard.</summary>
    private sealed class FakeClipboard : IRemoteClipboard
    {
        public string Text = "";
        public string? Error;
        public Action? During;
        public (string Text, string? Error) Get() { During?.Invoke(); return Error == null ? (Text, null) : ("", Error); }
        public string? Set(string text) { During?.Invoke(); if (Error == null) Text = text; return Error; }
    }

    private static readonly MonitorInfo Primary = new(0, @"\\.\DISPLAY1", 0, 0, 1920, 1080, true, 1);

    private sealed class Harness
    {
        public readonly FakeSink Sink = new();
        public MonitorInfo? Monitor = Primary;
        public bool Locked;
        public long Now = 1000;
        public readonly List<(string Who, bool On)> Changes = new();
        public readonly RemoteControl Control;

        public readonly FakeClipboard Clipboard = new();

        public Harness(bool allowed = true, bool clipboard = true)
        {
            Control = new RemoteControl(Sink, () => Monitor, () => Locked, allowed, (c, on) => Changes.Add((c.Who, on)),
                focusDelay: TimeSpan.Zero, clockMs: () => Now,
                clipboard: clipboard ? Clipboard : null, watchInterval: TimeSpan.FromMilliseconds(5));
        }

        public (RemoteClient Client, BlockingCollection<JsonElement> Inbox) Client(string who)
        {
            var inbox = new BlockingCollection<JsonElement>();
            return (new RemoteClient(who, json => inbox.Add(JsonDocument.Parse(json).RootElement.Clone())), inbox);
        }

        public bool Send(RemoteClient c, string json) => Control.Handle(c, JsonDocument.Parse(json).RootElement);
    }

    private static JsonElement Next(BlockingCollection<JsonElement> inbox, string type)
    {
        while (inbox.TryTake(out var m, TimeSpan.FromSeconds(5)))
            if (m.GetProperty("type").GetString() == type) return m;
        throw new Xunit.Sdk.XunitException($"no {type} message");
    }

    [Fact]
    public void ViewerWithoutControlInjectsNothing()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("a");
        Assert.True(h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}"""));
        Assert.Empty(h.Sink.Events);
        Assert.False(h.Send(c, """{"type":"keyframe"}""")); // not ours: the caller handles it
        Assert.Empty(inbox);
    }

    [Fact]
    public void ClickAfterControlOnMovesThenPressesAndReleases()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        var state = Next(inbox, "control");
        Assert.True(state.GetProperty("active").GetBoolean());
        Assert.True(state.GetProperty("allowed").GetBoolean());
        Assert.Equal([("a", true)], h.Changes);

        h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        Assert.Equal([
            InputEvent.MoveTo(32768, 32768), // pixel (960, 540) of 1920x1080
            InputEvent.Mouse(MouseButton.Left, true),
            InputEvent.Mouse(MouseButton.Left, false),
        ], h.Sink.Events);
    }

    [Fact]
    public void DoubleClickAndRightClick()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"click","x":0,"y":0,"count":2}""");
        Assert.Equal(4, h.Sink.Events.Count(e => e.Kind == InputKind.Button));
        h.Sink.Events.Clear();
        h.Send(c, """{"type":"mouse","action":"click","x":0,"y":0,"button":"right","count":99}""");
        Assert.Equal([InputEvent.MoveTo(0, 0), InputEvent.Mouse(MouseButton.Right, true), InputEvent.Mouse(MouseButton.Right, false),
            InputEvent.Mouse(MouseButton.Right, true), InputEvent.Mouse(MouseButton.Right, false),
            InputEvent.Mouse(MouseButton.Right, true), InputEvent.Mouse(MouseButton.Right, false)], h.Sink.Events); // count clamped to 3
    }

    [Fact]
    public void OnlyOneControllerAtATime()
    {
        var h = new Harness();
        var (a, _) = h.Client("a");
        var (b, inboxB) = h.Client("b");
        h.Send(a, """{"type":"control","on":true}""");
        h.Send(b, """{"type":"control","on":true}""");
        var refused = Next(inboxB, "control");
        Assert.False(refused.GetProperty("active").GetBoolean());
        Assert.Equal("다른 기기가 조작 중", refused.GetProperty("message").GetString());
        h.Send(b, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        Assert.Empty(h.Sink.Events);

        h.Control.Leave(a);
        h.Send(b, """{"type":"control","on":true}""");
        Assert.True(Next(inboxB, "control").GetProperty("active").GetBoolean());
        Assert.Same(b, h.Control.Controller);
    }

    [Fact]
    public void NotAllowedByConfigRefuses()
    {
        var h = new Harness(allowed: false);
        var (c, inbox) = h.Client("a");
        Assert.False(Next(inboxOf(h, c, inbox), "control").GetProperty("allowed").GetBoolean());
        h.Send(c, """{"type":"control","on":true}""");
        var m = Next(inbox, "control");
        Assert.False(m.GetProperty("active").GetBoolean());
        Assert.Null(h.Control.Controller);
        h.Send(c, """{"type":"text","text":"x"}""");
        Assert.Empty(h.Sink.Events);

        static BlockingCollection<JsonElement> inboxOf(Harness h, RemoteClient c, BlockingCollection<JsonElement> inbox)
        {
            c.Send(h.Control.StateJson(c));
            return inbox;
        }
    }

    [Fact]
    public void HeldButtonIsReleasedWhenTheSocketCloses()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"down","x":0.1,"y":0.1}""");
        h.Send(c, """{"type":"mouse","action":"down","x":0.1,"y":0.1}"""); // already held: ignored
        h.Send(c, """{"type":"mouse","action":"move","x":0.2,"y":0.2}""");
        Assert.Equal(1, h.Sink.Events.Count(e => e is { Kind: InputKind.Button, Down: true }));
        h.Control.Leave(c);
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
        Assert.Equal(("a", false), h.Changes[^1]);
        // After the release an "up" for that drag injects nothing (no stray button-up).
        int n = h.Sink.Events.Count;
        h.Send(c, """{"type":"mouse","action":"up","x":0.2,"y":0.2}""");
        Assert.Equal(n, h.Sink.Events.Count);
    }

    [Fact]
    public void ControlOffReleasesHeldButtons()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"down","x":0.1,"y":0.1,"button":"right"}""");
        h.Send(c, """{"type":"control","on":false}""");
        Assert.Equal(InputEvent.Mouse(MouseButton.Right, false), h.Sink.Events[^1]);
        Next(inbox, "control");
        Assert.False(Next(inbox, "control").GetProperty("active").GetBoolean());
    }

    [Fact]
    public void DragDownMoveUp()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"down","x":0,"y":0}""");
        h.Send(c, """{"type":"mouse","action":"move","x":1,"y":1}""");
        h.Send(c, """{"type":"mouse","action":"up","x":1,"y":1}""");
        Assert.Equal([InputEvent.MoveTo(0, 0), InputEvent.Mouse(MouseButton.Left, true), InputEvent.MoveTo(65502, 65476),
            InputEvent.MoveTo(65502, 65476), InputEvent.Mouse(MouseButton.Left, false)], h.Sink.Events); // last pixel (1919, 1079)
    }

    [Fact]
    public void WheelIsClampedAndGoesWhereTheFingerIs()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"wheel","x":0.5,"y":0.5,"dy":-99999,"dx":60}""");
        Assert.Equal([InputEvent.MoveTo(32768, 32768), InputEvent.Wheel(-RemoteControl.MaxWheel, false), InputEvent.Wheel(60, true)], h.Sink.Events);
    }

    [Theory]
    [InlineData("""{"type":"mouse","action":"click","x":"0.5","y":0.5}""")]
    [InlineData("""{"type":"mouse","action":"click","y":0.5}""")]
    [InlineData("""{"type":"mouse","action":"explode","x":0.5,"y":0.5}""")]
    [InlineData("""{"type":"mouse","action":"click","x":0.5,"y":0.5,"monitor":1}""")] // sent for another monitor
    [InlineData("""{"type":"key","vk":1}""")] // VK_LBUTTON
    [InlineData("""{"type":"key","vk":2}""")]
    [InlineData("""{"type":"key","vk":300}""")]
    [InlineData("""{"type":"key","vk":95}""")] // VK_SLEEP
    [InlineData("""{"type":"key"}""")]
    [InlineData("""{"type":"text","text":""}""")]
    [InlineData("""{"type":"text","text":"\u0001\u0002"}""")]
    [InlineData("""{"type":"text","text":42}""")]
    public void InvalidMessagesInjectNothing(string json)
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, json);
        Assert.Empty(h.Sink.Events);
    }

    [Fact]
    public void OutOfRangeCoordinatesAreClampedOntoTheMonitor()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"move","x":-5,"y":7}""");
        Assert.Equal([InputEvent.MoveTo(0, 65476)], h.Sink.Events);
    }

    [Fact]
    public void KeyComboPressesModifiersAroundTheKey()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"key","vk":67,"mods":["ctrl","shift","ctrl","bogus"]}""");
        Assert.Equal([
            InputEvent.Key(0x11, true), InputEvent.Key(0x10, true),
            InputEvent.Key(67, true), InputEvent.Key(67, false),
            InputEvent.Key(0x10, false), InputEvent.Key(0x11, false),
        ], h.Sink.Events);
    }

    [Fact]
    public void TextBecomesUnicodePresses()
    {
        var ev = RemoteControl.TextEvents("가a\r\nb\n\t\u0007😀");
        var expected = new List<InputEvent>();
        void Char(char ch) { expected.Add(InputEvent.Char(ch, true)); expected.Add(InputEvent.Char(ch, false)); }
        void Key(ushort vk) { expected.Add(InputEvent.Key(vk, true)); expected.Add(InputEvent.Key(vk, false)); }
        Char('가'); Char('a'); Key(0x0D); Char('b'); Key(0x0D); Key(0x09);
        Char('\uD83D'); Char('\uDE00');
        Assert.Equal(expected, ev);
    }

    [Fact]
    public void LongTextIsCut()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, JsonSerializer.Serialize(new { type = "text", text = new string('x', 2000) }));
        Assert.Equal(RemoteControl.MaxText * 2, h.Sink.Events.Count);
    }

    [Fact]
    public void RateLimitDropsFloodsButNeverAButtonRelease()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"down","x":0,"y":0}""");
        for (int i = 0; i < 500; i++) h.Send(c, """{"type":"mouse","action":"move","x":0.5,"y":0.5}""");
        int moves = h.Sink.Events.Count(e => e.Kind == InputKind.Move);
        Assert.Equal(RemoteControl.RatePerSecond + 1, moves); // one second's worth of moves, plus the down (its own budget)
        h.Send(c, """{"type":"mouse","action":"up","x":0.5,"y":0.5}""");
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
        h.Now += 1000; // refilled
        h.Send(c, """{"type":"mouse","action":"move","x":0.5,"y":0.5}""");
        Assert.Equal(moves + 2, h.Sink.Events.Count(e => e.Kind == InputKind.Move));
    }

    [Fact]
    public void LockedPcGetsNoInput()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Locked = true;
        h.Send(c, """{"type":"text","text":"secret"}""");
        h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        Assert.Empty(h.Sink.Events);
    }

    [Fact]
    public void ElevatedTargetSendsANoticeOnce()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Sink.IsBlocked = true;
        h.Sink.Editable = null;
        h.Send(c, """{"type":"key","vk":65}""");
        h.Send(c, """{"type":"key","vk":66}""");
        Assert.Contains("관리자 권한", Next(inbox, "notice").GetProperty("message").GetString());
        Assert.False(inbox.TryTake(out _, 100)); // throttled: one notice per 5 s
    }

    [Fact]
    public void PartialSendReleasesHeldButtonsAndTellsThePhone()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Sink.Accept = 1;
        h.Send(c, """{"type":"mouse","action":"down","x":0.5,"y":0.5}"""); // only the move went in
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
        Assert.Equal("notice", Next(inbox, "notice").GetProperty("type").GetString());
    }

    [Fact]
    public void ClickReportsWhetherATextFieldHasTheFocus()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        Assert.True(Next(inbox, "focus").GetProperty("editable").GetBoolean());
        h.Sink.Editable = false;
        h.Send(c, """{"type":"key","vk":9}"""); // Tab moves the focus
        Assert.False(Next(inbox, "focus").GetProperty("editable").GetBoolean());
    }

    [Fact]
    public void SecondaryMonitorLeftOfThePrimaryMapsIntoTheVirtualDesktop()
    {
        // Virtual desktop: a 2560x1440 monitor left of the 1920x1080 primary, its top 200 px higher.
        var vs = (X: -2560, Y: -200, Width: 4480, Height: 1440);
        var left = new MonitorInfo(1, @"\\.\DISPLAY2", -2560, -200, 2560, 1440, false, 1);
        Assert.Equal((-2560, -200), RemoteControl.ToDesktop(left, 0, 0));
        Assert.Equal((-1, 1239), RemoteControl.ToDesktop(left, 1, 1)); // last pixel, not the next monitor
        Assert.Equal((-1280, 520), RemoteControl.ToDesktop(left, 0.5, 0.5));
        Assert.Equal((0, 0), RemoteControl.ToAbsolute(vs, -2560, -200));
        // ceil(p * 65536 / size): the last pixel of each axis, and the primary's origin 2560 px in / 200 px down.
        Assert.Equal((65522, 65491), RemoteControl.ToAbsolute(vs, 1919, 1239));
        Assert.Equal((37450, 9103), RemoteControl.ToAbsolute(vs, 0, 0));
    }

    [Fact]
    public void MouseUsesTheStreamedMonitor()
    {
        var h = new Harness();
        h.Sink.Screen = (-2560, -200, 4480, 1440);
        h.Monitor = new MonitorInfo(1, @"\\.\DISPLAY2", -2560, -200, 2560, 1440, false, 1);
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"move","x":0,"y":0,"monitor":1}""");
        Assert.Equal([InputEvent.MoveTo(0, 0)], h.Sink.Events);
        h.Monitor = null; // nothing streams: no mapping
        h.Send(c, """{"type":"mouse","action":"move","x":0.5,"y":0.5}""");
        Assert.Single(h.Sink.Events);
    }

    [Fact]
    public void CursorIsRelativeToTheMonitorAndHiddenOffIt()
    {
        var m = new MonitorInfo(1, "x", -1920, 0, 1920, 1080, false, 1);
        var inside = ScreenStreamer.CursorSample.Relative(m, -960, 540, showing: true);
        Assert.True(inside.Visible);
        Assert.Equal(0.5003, inside.X, 4);
        Assert.False(ScreenStreamer.CursorSample.Relative(m, 10, 540, showing: true).Visible); // on the primary
        Assert.False(ScreenStreamer.CursorSample.Relative(m, -960, 540, showing: false).Visible);
    }

    [Theory]
    [InlineData(1920)]
    [InlineData(4480)]
    [InlineData(1366)]
    [InlineData(7)]
    public void AbsoluteCoordinatesMapBackToTheSamePixel(int size)
    {
        // Windows turns an absolute coordinate a back into pixel floor(a * size / 65536).
        for (int p = 0; p < size; p++)
        {
            var (a, _) = RemoteControl.ToAbsolute((0, 0, size, 1), p, 0);
            Assert.InRange(a, 0, 65535);
            Assert.Equal(p, (int)((long)a * size / 65536));
        }
    }

    [Theory]
    [InlineData("""{"type":"mouse","action":"up","x":0.5,"y":0.5,"monitor":1}""")] // sent for the old monitor
    [InlineData("""{"type":"mouse","action":"up"}""")]                            // no coordinates
    public void ButtonUpIsNeverDropped(string up)
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"down","x":0.5,"y":0.5}""");
        h.Sink.Events.Clear();
        h.Send(c, up);
        Assert.Equal([InputEvent.Mouse(MouseButton.Left, false)], h.Sink.Events);
    }

    [Fact]
    public void ButtonUpGoesThroughWithoutAStreamedMonitorAndWhileLocked()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"down","x":0.5,"y":0.5}""");
        h.Monitor = null;
        h.Locked = true;
        h.Sink.Events.Clear();
        h.Send(c, """{"type":"mouse","action":"up","x":0.5,"y":0.5}""");
        Assert.Equal([InputEvent.Mouse(MouseButton.Left, false)], h.Sink.Events);
    }

    [Fact]
    public void MonitorChangeReleasesADragAndOnlyTheControllerMaySwitch()
    {
        var h = new Harness();
        var (a, _) = h.Client("a");
        var (b, _) = h.Client("b");
        Assert.True(h.Control.MaySwitchMonitor(b)); // nobody controls
        h.Send(a, """{"type":"control","on":true}""");
        Assert.True(h.Control.MaySwitchMonitor(a));
        Assert.False(h.Control.MaySwitchMonitor(b));
        h.Send(a, """{"type":"mouse","action":"down","x":0.5,"y":0.5}""");
        h.Control.MonitorChanged();
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
        int n = h.Sink.Events.Count;
        h.Send(a, """{"type":"mouse","action":"up","x":0.5,"y":0.5}"""); // already released
        Assert.Equal(n, h.Sink.Events.Count);
    }

    [Fact]
    public void NothingIsInjectedAfterLeaveEvenWhenRacing()
    {
        // A reader thread keeps pressing while the socket closes: every press must be matched by a release, and
        // nothing may go in after Leave returned.
        for (int round = 0; round < 50; round++)
        {
            var h = new Harness();
            h.Now = 0;
            var (c, _) = h.Client("a");
            h.Send(c, """{"type":"control","on":true}""");
            var go = new ManualResetEventSlim();
            var reader = Task.Run(() =>
            {
                go.Wait();
                for (int i = 0; i < 200; i++)
                {
                    h.Send(c, """{"type":"mouse","action":"down","x":0.5,"y":0.5}""");
                    h.Send(c, """{"type":"mouse","action":"up","x":0.5,"y":0.5}""");
                }
            });
            go.Set();
            Thread.Sleep(round % 3);
            h.Control.Leave(c);
            int afterLeave;
            lock (h.Sink.Events) afterLeave = h.Sink.Events.Count;
            reader.Wait();
            lock (h.Sink.Events)
            {
                Assert.Equal(afterLeave, h.Sink.Events.Count);
                var buttons = h.Sink.Events.Where(e => e.Kind == InputKind.Button).ToList();
                Assert.Equal(buttons.Count(e => e.Down), buttons.Count(e => !e.Down));
                Assert.True(buttons.Count == 0 || !buttons[^1].Down);
            }
        }
    }

    [Fact]
    public void SameDeviceReconnectingTakesOverAndReleasesTheOldDrag()
    {
        var h = new Harness();
        var (old, oldInbox) = h.Client("phone1");
        var (fresh, freshInbox) = h.Client("phone1");
        var (other, otherInbox) = h.Client("phone2");
        h.Send(old, """{"type":"control","on":true}""");
        h.Send(old, """{"type":"mouse","action":"down","x":0.5,"y":0.5}""");
        h.Send(fresh, """{"type":"control","on":true}""");
        Assert.Same(fresh, h.Control.Controller);
        Assert.True(Next(freshInbox, "control").GetProperty("active").GetBoolean());
        Next(oldInbox, "control");
        Assert.Equal("ended", Next(oldInbox, "control").GetProperty("code").GetString());
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
        Assert.Equal([("phone1", true)], h.Changes); // still one control session

        h.Send(other, """{"type":"control","on":true}""");
        Assert.Equal("busy", Next(otherInbox, "control").GetProperty("code").GetString());
        h.Send(old, """{"type":"mouse","action":"click","x":0.5,"y":0.5}"""); // the replaced connection: ignored
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
        Assert.Equal(3, h.Sink.Events.Count);
    }

    [Fact]
    public void RevokedDeviceLosesControl()
    {
        var revoked = new HashSet<string>();
        var sink = new FakeSink();
        var changes = new List<bool>();
        var rc = new RemoteControl(sink, () => Primary, () => false, true, (_, on) => changes.Add(on), TimeSpan.Zero, deviceActive: who => !revoked.Contains(who));
        var inbox = new BlockingCollection<JsonElement>();
        var c = new RemoteClient("phone1", json => inbox.Add(JsonDocument.Parse(json).RootElement.Clone()));
        rc.Handle(c, JsonDocument.Parse("""{"type":"control","on":true}""").RootElement);
        rc.Handle(c, JsonDocument.Parse("""{"type":"mouse","action":"down","x":0.5,"y":0.5}""").RootElement);
        revoked.Add("phone1");
        rc.Handle(c, JsonDocument.Parse("""{"type":"mouse","action":"move","x":0.1,"y":0.1}""").RootElement);
        Assert.Null(rc.Controller);
        Assert.Equal([InputEvent.MoveTo(32768, 32768), InputEvent.Mouse(MouseButton.Left, true), InputEvent.Mouse(MouseButton.Left, false)], sink.Events);
        Assert.Equal([true, false], changes);

        // The revoke endpoint ends it at once too.
        revoked.Clear();
        rc.Handle(c, JsonDocument.Parse("""{"type":"control","on":true}""").RootElement);
        rc.EndForDevice("phone2");
        Assert.Same(c, rc.Controller);
        rc.EndForDevice("phone1");
        Assert.Null(rc.Controller);
    }

    [Fact]
    public void ThePcCanDisconnectTheController()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("a");
        Assert.False(h.Control.Disconnect());
        h.Send(c, """{"type":"control","on":true}""");
        h.Send(c, """{"type":"mouse","action":"down","x":0.5,"y":0.5}""");
        Assert.True(h.Control.Disconnect());
        Assert.Null(h.Control.Controller);
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
        Next(inbox, "control");
        var ended = Next(inbox, "control");
        Assert.False(ended.GetProperty("active").GetBoolean());
        Assert.Equal("ended", ended.GetProperty("code").GetString());
    }

    [Fact]
    public void LongTextCostsMoreTokens()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        var line = JsonSerializer.Serialize(new { type = "text", text = new string('x', 500) }); // 10 tokens each
        for (int i = 0; i < 20; i++) h.Send(c, line);
        Assert.Equal(12 * 1000, h.Sink.Events.Count); // 120 tokens = 12 lines of 500 characters (2 events each)
    }

    [Fact]
    public void CutNeverSplitsASurrogatePair()
    {
        var text = new string('a', RemoteControl.MaxText - 1) + "😀";
        Assert.Equal(RemoteControl.MaxText - 1, RemoteControl.Cut(text, RemoteControl.MaxText).Length);
        Assert.Equal("abc", RemoteControl.Cut("abc", RemoteControl.MaxText));
    }

    [Fact]
    public void PartialKeyBatchReleasesTheModifiers()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Sink.Accept = 2; // Ctrl down, Alt down went in, then the PC stopped taking input
        h.Send(c, """{"type":"key","vk":84,"mods":["ctrl","alt"]}""");
        h.Sink.Accept = null;
        Assert.Equal([InputEvent.Key(0x11, true), InputEvent.Key(0x12, true), InputEvent.Key(0x12, false), InputEvent.Key(0x11, false)], h.Sink.Events);
    }

    [Fact]
    public void PartialClickReleasesTheButton()
    {
        var h = new Harness();
        var (c, _) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        h.Sink.Accept = 2; // move + down, not the up
        h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        h.Sink.Accept = null;
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
    }

    [Fact]
    public void Win32InputStructHasTheNativeSize()
    {
        // INPUT is 40 bytes on x64, 28 on x86; a wrong size makes SendInput fail with ERROR_INVALID_PARAMETER.
        Assert.Equal(IntPtr.Size == 8 ? 40 : 28, Win32InputSink.InputSize);
    }

    // ---- 0.2.238: clipboard, modifiers on the mouse, silent phone, focus watch

    private static (Harness H, RemoteClient C, BlockingCollection<JsonElement> Inbox) Controlling(bool clipboard = true)
    {
        var h = new Harness(clipboard: clipboard);
        var (c, inbox) = h.Client("a");
        h.Send(c, """{"type":"control","on":true}""");
        return (h, c, inbox);
    }

    [Fact]
    public void TheStateListsWhatTheHostCanDo()
    {
        var (_, _, inbox) = Controlling();
        var f = Next(inbox, "control").GetProperty("features").EnumerateArray().Select(x => x.GetString()).ToList();
        Assert.Equal(["mouseMods", "alive", "caret", "clipboard"], f);
        var (_, _, without) = Controlling(clipboard: false);
        Assert.DoesNotContain("clipboard", Next(without, "control").GetProperty("features").EnumerateArray().Select(x => x.GetString()));
    }

    [Fact]
    public void PastePutsTheTextOnThePcAndPressesCtrlV()
    {
        var (h, c, _) = Controlling();
        h.Send(c, """{"type":"clip","action":"set","text":"한글 😀"}""");
        Assert.Equal("한글 😀", h.Clipboard.Text);
        Assert.Equal([InputEvent.Key(0x11, true), InputEvent.Key(0x56, true), InputEvent.Key(0x56, false), InputEvent.Key(0x11, false)], h.Sink.Events);
    }

    [Fact]
    public void CopyAnswersWithThePcTextCutToTheLimit()
    {
        var (h, c, inbox) = Controlling();
        h.Clipboard.Text = new string('가', RemoteControl.MaxClip + 5);
        h.Send(c, """{"type":"clip","action":"get"}""");
        var m = Next(inbox, "clip");
        Assert.Equal(RemoteControl.MaxClip, m.GetProperty("text").GetString()!.Length);
        Assert.True(m.GetProperty("truncated").GetBoolean());
        h.Clipboard.Error = "busy";
        h.Send(c, """{"type":"clip","action":"get"}""");
        m = Next(inbox, "clip");
        Assert.Equal("", m.GetProperty("text").GetString());
        Assert.Equal("busy", m.GetProperty("error").GetString());
        Assert.Empty(h.Sink.Events);
    }

    [Fact]
    public void ClipboardNeedsControlAndAnUnlockedPc()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("viewer");
        h.Clipboard.Text = "secret";
        h.Send(c, """{"type":"clip","action":"get"}""");
        h.Send(c, """{"type":"clip","action":"set","text":"x"}""");
        Assert.Equal("secret", h.Clipboard.Text);
        Assert.Empty(inbox);
        h.Send(c, """{"type":"control","on":true}""");
        Next(inbox, "control");
        h.Locked = true;
        h.Send(c, """{"type":"clip","action":"get"}""");
        Assert.Empty(inbox);
        // Control lost while the clipboard was being read: the text stays on the PC, and no Ctrl+V goes in.
        h.Locked = false;
        h.Clipboard.During = () => h.Control.Disconnect();
        h.Send(c, """{"type":"clip","action":"get"}""");
        Assert.DoesNotContain(inbox, m => m.GetProperty("type").GetString() == "clip");
        Assert.Empty(h.Sink.Events);
    }

    [Theory]
    [InlineData("""{"type":"clip"}""")]
    [InlineData("""{"type":"clip","action":"set"}""")]
    [InlineData("""{"type":"clip","action":"set","text":7}""")]
    [InlineData("""{"type":"clip","action":"set","text":""}""")]
    [InlineData("""{"type":"clip","action":"erase","text":"x"}""")]
    public void InvalidClipMessagesDoNothing(string json)
    {
        var (h, c, _) = Controlling();
        h.Clipboard.Text = "keep";
        Assert.True(h.Send(c, json));
        Assert.Equal("keep", h.Clipboard.Text);
        Assert.Empty(h.Sink.Events);
    }

    [Fact]
    public void TooLongOrRefusedPasteTellsThePhoneAndPressesNothing()
    {
        var (h, c, inbox) = Controlling();
        h.Send(c, JsonSerializer.Serialize(new { type = "clip", action = "set", text = new string('a', RemoteControl.MaxClip + 1) }));
        Next(inbox, "notice");
        h.Clipboard.Error = "busy";
        h.Send(c, """{"type":"clip","action":"set","text":"x"}""");
        Next(inbox, "notice");
        Assert.Empty(h.Sink.Events);
    }

    [Fact]
    public void ClipboardRequestsAreLimited()
    {
        var (h, c, _) = Controlling();
        int reads = 0;
        h.Clipboard.During = () => reads++;
        for (int i = 0; i < 100; i++) h.Send(c, """{"type":"clip","action":"get"}""");
        Assert.Equal(RemoteControl.RatePerSecond / 10, reads);
    }

    [Fact]
    public void ModifiersWrapAClickAndTheWheel()
    {
        var (h, c, _) = Controlling();
        h.Send(c, """{"type":"mouse","action":"click","x":0,"y":0,"mods":["ctrl","shift","nope"]}""");
        Assert.Equal([InputEvent.MoveTo(0, 0), InputEvent.Key(0x11, true), InputEvent.Key(0x10, true), InputEvent.Mouse(MouseButton.Left, true),
            InputEvent.Mouse(MouseButton.Left, false), InputEvent.Key(0x10, false), InputEvent.Key(0x11, false)], h.Sink.Events);
        h.Sink.Events.Clear();
        h.Send(c, """{"type":"mouse","action":"wheel","x":0,"y":0,"dy":120,"mods":["ctrl"]}""");
        Assert.Equal([InputEvent.MoveTo(0, 0), InputEvent.Key(0x11, true), InputEvent.Wheel(120, false), InputEvent.Key(0x11, false)], h.Sink.Events);
        h.Sink.Events.Clear();
        h.Send(c, """{"type":"mouse","action":"down","x":0,"y":0,"mods":["ctrl"]}"""); // a drag holds no keys between messages
        Assert.DoesNotContain(h.Sink.Events, e => e.Kind == InputKind.Key);
    }

    [Fact]
    public void AFloodOfMovesNeverCostsAClick()
    {
        var (h, c, _) = Controlling();
        for (int i = 0; i < 500; i++) h.Send(c, """{"type":"mouse","action":"move","x":0.5,"y":0.5}""");
        Assert.Equal(RemoteControl.RatePerSecond, h.Sink.Events.Count);
        h.Sink.Events.Clear();
        h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        Assert.Equal(3, h.Sink.Events.Count);
    }

    [Fact]
    public void ADragOfAPhoneThatWentSilentIsReleased()
    {
        var (h, c, _) = Controlling();
        h.Send(c, """{"type":"mouse","action":"down","x":0.1,"y":0.1,"alive":true}""");
        h.Now += RemoteControl.AliveMs - 1;
        Assert.True(h.Control.CheckAlive());
        h.Send(c, """{"type":"mouse","action":"move","x":0.2,"y":0.2}"""); // still there
        h.Now += RemoteControl.AliveMs - 1;
        Assert.True(h.Control.CheckAlive());
        h.Now += 1;
        Assert.False(h.Control.CheckAlive());
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, false), h.Sink.Events[^1]);
        // An older phone does not report in: its drag may rest as long as it likes.
        h.Send(c, """{"type":"mouse","action":"down","x":0.1,"y":0.1}""");
        h.Now += 60_000;
        Assert.False(h.Control.CheckAlive());
        Assert.Equal(InputEvent.Mouse(MouseButton.Left, true), h.Sink.Events[^1]);
    }

    [Fact]
    public void FocusTellsWhereTheCaretIsAndWhenItMovesOrLeaves()
    {
        var (h, c, inbox) = Controlling();
        h.Monitor = new MonitorInfo(1, "2", -1000, 100, 1000, 500, false, 1); // left of the primary
        h.Sink.Caret = new PixelRect(-500, 350, 2, 20);
        h.Sink.Field = new PixelRect(-600, 340, 400, 50);
        h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        var f = Next(inbox, "focus");
        Assert.True(f.GetProperty("editable").GetBoolean());
        Assert.Equal([0.5, 0.5, 0.002, 0.04], f.GetProperty("caret").EnumerateArray().Select(x => x.GetDouble()));
        Assert.Equal([0.4, 0.48, 0.4, 0.1], f.GetProperty("field").EnumerateArray().Select(x => x.GetDouble()));
        h.Sink.Caret = new PixelRect(-400, 350, 2, 20);
        Assert.Equal(0.6, Next(inbox, "caret").GetProperty("caret")[0].GetDouble());
        h.Sink.Editable = false;
        Assert.False(Next(inbox, "focus").GetProperty("editable").GetBoolean());
    }

    [Fact]
    public void ACaretOnAnotherMonitorHasNoPosition()
    {
        var (h, c, inbox) = Controlling();
        h.Sink.Caret = new PixelRect(5000, 350, 2, 20);
        h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        Assert.Equal(JsonValueKind.Null, Next(inbox, "focus").GetProperty("caret").ValueKind);
    }

    [Fact]
    public void NoFocusIsReadForAPhoneThatOnlyWatches()
    {
        var h = new Harness();
        var (c, inbox) = h.Client("viewer");
        h.Send(c, """{"type":"mouse","action":"click","x":0.5,"y":0.5}""");
        h.Send(c, """{"type":"key","vk":9}""");
        Thread.Sleep(50);
        Assert.Empty(inbox);
    }

    /// <summary>Monitors with negative origins and different sizes (Windows scales differ; rectangles are physical): every corner comes back.</summary>
    [Theory]
    [InlineData(-1920, 200, 1920, 1080)]
    [InlineData(0, 0, 3840, 2160)]
    [InlineData(3840, -400, 1440, 2560)]
    public void EveryMonitorCornerMapsBackToItsPixel(int left, int top, int w, int h)
    {
        var vs = (X: -1920, Y: -400, Width: 7200, Height: 2560);
        var m = new MonitorInfo(0, "m", left, top, w, h, false, 1);
        foreach (var (nx, ny, px, py) in new[] { (0.0, 0.0, left, top), (1.0, 1.0, left + w - 1, top + h - 1), (0.5, 0.5, left + w / 2, top + h / 2) })
        {
            var p = RemoteControl.ToDesktop(m, nx, ny);
            Assert.Equal((px, py), p);
            var (ax, ay) = RemoteControl.ToAbsolute(vs, p.X, p.Y);
            Assert.Equal((px, py), (vs.X + (int)((long)ax * vs.Width / 65536), vs.Y + (int)((long)ay * vs.Height / 65536)));
        }
    }
}
