using Pkshell.Core.External;

// Same verbs and behavior as `psh console-info | console-reader | pty-hold` (Pkshell/Program.cs).
return args switch
{
    ["console-info", .. var pids] when pids.Length > 0 && pids.All(p => int.TryParse(p, out _)) => ConsoleHelpers.RunConsoleInfo(pids.Select(int.Parse)),
    ["console-reader", var p] when int.TryParse(p, out var pid) => ConsoleHelpers.RunConsoleReader(pid),
    ["pty-hold", var spec] => Pkshell.Core.Pty.PtyHolder.Main(spec),
    _ => Usage(),
};

static int Usage()
{
    Console.Error.WriteLine("usage: psh-helper console-info <pid>... | console-reader <pid> | pty-hold <pty.json>  (internal helpers of psh serve)");
    return 2;
}
