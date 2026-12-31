// 1.7.21 local IPC protocol test tool (SecurePipeTest.exe):
//   SecurePipeTest.exe --selftest
//   SecurePipeTest.exe --server [pipeName]     (simulates YanYuRemoteSvc: state JSON + synthetic AU; reads hello/input/keyframe)
//   SecurePipeTest.exe --client [pipeName]     (simulates the host main app: sends hello/input/keyframe; verifies state + AU)
// Same framing as YanYuRemoteSvc / SecureDesktopBridge (see svc/PROTOCOL.md). Default test pipe: yanyu_secure_ipc_test
using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using System.IO.Pipes;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

static class SecurePipeTest
{
    static int Main(string[] args)
    {
        string mode = args.Length > 0 ? args[0] : "--selftest";
        string pipe = args.Length > 1 ? args[1] : "yanyu_secure_ipc_test";
        if (mode == "--selftest") return SelfTest();
        if (mode == "--server") return Server(pipe);
        if (mode == "--client") return Client(pipe);
        Console.WriteLine("usage: --selftest | --server [pipe] | --client [pipe]");
        return 2;
    }

    static int SelfTest()
    {
        int ok = 0, total = 0;
        // state JSON roundtrip
        JavaScriptSerializer js = new JavaScriptSerializer();
        Dictionary<string, object> st = new Dictionary<string, object>();
        st["t"] = "state"; st["secure"] = true; st["w"] = 1280; st["h"] = 720; st["helper"] = true;
        string json = js.Serialize(st);
        IDictionary back = js.DeserializeObject(json) as IDictionary;
        total++; if (back != null && (bool)back["secure"] && Convert.ToInt32(back["w"]) == 1280 && (bool)back["helper"]) ok++;
        Console.WriteLine("state JSON roundtrip: " + json + " -> OK");
        // AU block build/parse roundtrip: [ptsMs u64 LE][key u8][w u16 LE][h u16 LE][len u32 LE][au]
        byte[] au = new byte[] { 0, 0, 0, 1, 0x67, 0x64, 0, 0, 0, 1, 0x68, 0xEE, 0, 0, 0, 1, 0x65, 0x88 };
        byte[] block = BuildAuBlock(123456789L, true, 1280, 720, au);
        long pts; bool key; int w, h; byte[] parsed;
        bool p = ParseAuBlock(block, out pts, out key, out w, out h, out parsed);
        bool auOk = p && pts == 123456789L && key && w == 1280 && h == 720 && BytesEqual(au, parsed);
        total++; if (auOk) ok++;
        Console.WriteLine("AU block roundtrip: len=" + block.Length + " pts=" + pts + " key=" + key + " " + w + "x" + h + " " + (auOk ? "OK" : "FAIL"));
        // input frame roundtrip (client -> service: [u32 LE len][json])
        string inJson = "{\"t\":\"input\",\"ev\":{\"t\":\"move\",\"x\":0.5,\"y\":0.25}}";
        byte[] framed = FrameJson(inJson);
        int flen = BitConverter.ToInt32(framed, 0);
        string backJson = Encoding.UTF8.GetString(framed, 4, flen);
        IDictionary m = js.DeserializeObject(backJson) as IDictionary;
        IDictionary ev = (m != null && m.Contains("ev")) ? m["ev"] as IDictionary : null;
        bool inOk = m != null && Convert.ToString(m["t"]) == "input" && ev != null && Convert.ToString(ev["t"]) == "move"
            && Math.Abs(Convert.ToDouble(ev["x"]) - 0.5) < 0.001;
        total++; if (inOk) ok++;
        Console.WriteLine("input frame roundtrip: " + backJson + " " + (inOk ? "OK" : "FAIL"));
        // service -> client frame: [u8 kind][u32 LE len][payload]
        byte[] fj = FrameService(0, Encoding.UTF8.GetBytes(json));
        total++; if ((fj[0] & 0xFF) == 0 && BitConverter.ToInt32(fj, 1) == Encoding.UTF8.GetByteCount(json)) ok++;
        Console.WriteLine("service frame kind/len: kind=" + (fj[0] & 0xFF) + " len=" + BitConverter.ToInt32(fj, 1) + " OK");
        Console.WriteLine("TOTAL checks=" + total + " ok=" + ok);
        return ok == total ? 0 : 1;
    }

    static byte[] BuildAuBlock(long ptsMs, bool key, int w, int h, byte[] au)
    {
        byte[] b = new byte[17 + au.Length];
        BitConverter.GetBytes((ulong)ptsMs).CopyTo(b, 0);
        b[8] = (byte)(key ? 1 : 0);
        BitConverter.GetBytes((ushort)w).CopyTo(b, 9);
        BitConverter.GetBytes((ushort)h).CopyTo(b, 11);
        BitConverter.GetBytes((uint)au.Length).CopyTo(b, 13);
        Buffer.BlockCopy(au, 0, b, 17, au.Length);
        return b;
    }
    static bool ParseAuBlock(byte[] b, out long pts, out bool key, out int w, out int h, out byte[] au)
    {
        pts = 0; key = false; w = 0; h = 0; au = null;
        if (b == null || b.Length < 17) return false;
        pts = (long)BitConverter.ToUInt64(b, 0);
        key = b[8] != 0;
        w = BitConverter.ToUInt16(b, 9);
        h = BitConverter.ToUInt16(b, 11);
        uint len = BitConverter.ToUInt32(b, 13);
        if (len == 0 || 17 + len > b.Length) return false;
        au = new byte[len]; Buffer.BlockCopy(b, 17, au, 0, (int)len);
        return true;
    }
    static bool BytesEqual(byte[] a, byte[] b)
    {
        if (a == null || b == null || a.Length != b.Length) return false;
        for (int i = 0; i < a.Length; i++) if (a[i] != b[i]) return false;
        return true;
    }
    static byte[] FrameJson(string json)
    {
        byte[] b = Encoding.UTF8.GetBytes(json);
        byte[] f = new byte[4 + b.Length];
        BitConverter.GetBytes((uint)b.Length).CopyTo(f, 0);
        Buffer.BlockCopy(b, 0, f, 4, b.Length);
        return f;
    }
    static byte[] FrameService(byte kind, byte[] payload)
    {
        byte[] f = new byte[5 + payload.Length];
        f[0] = kind;
        BitConverter.GetBytes((uint)payload.Length).CopyTo(f, 1);
        Buffer.BlockCopy(payload, 0, f, 5, payload.Length);
        return f;
    }

    static int Server(string pipe)
    {
        using (NamedPipeServerStream srv = new NamedPipeServerStream(pipe, PipeDirection.InOut, 1, PipeTransmissionMode.Byte, PipeOptions.None, 65536, 65536))
        {
            Console.WriteLine("[server] waiting for client on " + pipe);
            srv.WaitForConnection();
            string state = "{\"t\":\"state\",\"secure\":true,\"w\":1280,\"h\":720,\"helper\":true,\"desktop\":\"Winlogon\",\"session\":1}";
            WriteFrame(srv, FrameService(0, Encoding.UTF8.GetBytes(state)));
            byte[] au = new byte[4000];
            for (int i = 0; i < au.Length; i++) au[i] = (byte)(i * 7);
            au[0] = 0; au[1] = 0; au[2] = 0; au[3] = 1; au[4] = 0x65;
            WriteFrame(srv, FrameService(1, BuildAuBlock(1234, true, 1280, 720, au)));
            Console.WriteLine("[server] sent state + AU(len=" + au.Length + ")");
            int got = 0; byte[] lb = new byte[4];
            while (true)
            {
                if (!ReadExact(srv, lb, 4)) break;
                int len = BitConverter.ToInt32(lb, 0);
                if (len <= 0 || len > 1024 * 1024) break;
                byte[] b = new byte[len];
                if (!ReadExact(srv, b, len)) break;
                string json = Encoding.UTF8.GetString(b);
                Console.WriteLine("[server] client -> " + json);
                JavaScriptSerializer js = new JavaScriptSerializer();
                IDictionary m = js.DeserializeObject(json) as IDictionary;
                got++;
                if (m != null && Convert.ToString(m["t"]) == "keyframe")
                {
                    string bye = "{\"t\":\"bye\"}";
                    WriteFrame(srv, FrameService(0, Encoding.UTF8.GetBytes(bye)));
                    Console.WriteLine("[server] sent bye");
                    break;
                }
                if (got > 20) break;
            }
            Console.WriteLine("[server] done frames=" + got);
            return got >= 2 ? 0 : 1;
        }
    }
    static int Client(string pipe)
    {
        using (NamedPipeClientStream cli = new NamedPipeClientStream(".", pipe, PipeDirection.InOut))
        {
            Console.WriteLine("[client] connecting to " + pipe);
            cli.Connect(5000);
            WriteFrame(cli, FrameJson("{\"t\":\"hello\"}"));
            int sawState = 0, sawAu = 0, sawBye = 0;
            while (true)
            {
                byte[] hdr = new byte[5];
                if (!ReadExact(cli, hdr, 5)) break;
                int kind = hdr[0] & 0xFF;
                int len = BitConverter.ToInt32(hdr, 1);
                if (len <= 0 || len > 16 * 1024 * 1024) break;
                byte[] payload = new byte[len];
                if (!ReadExact(cli, payload, len)) break;
                if (kind == 0)
                {
                    string json = Encoding.UTF8.GetString(payload);
                    Console.WriteLine("[client] <- " + json);
                    JavaScriptSerializer js = new JavaScriptSerializer();
                    IDictionary m = js.DeserializeObject(json) as IDictionary;
                    if (m != null && Convert.ToString(m["t"]) == "state")
                    {
                        sawState++;
                        WriteFrame(cli, FrameJson("{\"t\":\"input\",\"ev\":{\"t\":\"move\",\"x\":0.5,\"y\":0.25}}"));
                        WriteFrame(cli, FrameJson("{\"t\":\"input\",\"ev\":{\"t\":\"key\",\"vk\":13,\"down\":true,\"mods\":0}}"));
                        WriteFrame(cli, FrameJson("{\"t\":\"keyframe\"}"));
                    }
                    else if (m != null && Convert.ToString(m["t"]) == "bye") { sawBye++; break; }
                }
                else if (kind == 1)
                {
                    long pts; bool key; int w, h; byte[] au;
                    bool ok = ParseAuBlock(payload, out pts, out key, out w, out h, out au);
                    Console.WriteLine("[client] <- AU ok=" + ok + " pts=" + pts + " key=" + key + " " + w + "x" + h + " len=" + (au == null ? 0 : au.Length));
                    if (ok) sawAu++;
                }
            }
            Console.WriteLine("[client] done state=" + sawState + " au=" + sawAu + " bye=" + sawBye);
            return (sawState > 0 && sawAu > 0 && sawBye > 0) ? 0 : 1;
        }
    }
    static void WriteFrame(Stream s, byte[] f) { s.Write(f, 0, f.Length); s.Flush(); }
    static bool ReadExact(Stream s, byte[] buf, int len)
    {
        int off = 0;
        while (off < len)
        {
            int n = s.Read(buf, off, len - off);
            if (n <= 0) return false;
            off += n;
        }
        return true;
    }
}
