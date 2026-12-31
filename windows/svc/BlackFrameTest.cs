using System;
class BlackTest {
    static bool IsBlackBgra(byte[] bgra, int w, int h) {
        if (bgra == null || w <= 0 || h <= 0) return true;
        int grid = 16; double sum = 0; int n = 0, dark = 0;
        int sx = Math.Max(1, w / grid), sy = Math.Max(1, h / grid);
        for (int gy = 0; gy < grid; gy++) { int y = gy * sy + sy / 2; if (y >= h) y = h - 1;
            for (int gx = 0; gx < grid; gx++) { int x = gx * sx + sx / 2; if (x >= w) x = w - 1;
                int o = (y * w + x) * 4; if (o + 3 >= bgra.Length) continue;
                double Y = 0.299 * bgra[o + 2] + 0.587 * bgra[o + 1] + 0.114 * bgra[o];
                sum += Y; n++; if (Y < 8) dark++; } }
        if (n == 0) return true; return (sum / n) < 8 || ((double)dark / n) > 0.99;
    }
    static byte[] Make(int w, int h, Func<int,int,int> lv) { byte[] b = new byte[w*h*4]; for (int y=0;y<h;y++) for (int x=0;x<w;x++){ int v=lv(x,y); int o=(y*w+x)*4; b[o]=(byte)v; b[o+1]=(byte)v; b[o+2]=(byte)v; b[o+3]=255; } return b; }
    static int Main() {
        int w=64,h=36; int fail=0;
        Action<string,byte[],bool> t = (name, buf, expect) => { bool got=IsBlackBgra(buf,w,h); Console.WriteLine(name + " -> isBlack=" + got + " expect=" + expect + (got==expect?" OK":" FAIL")); if(got!=expect) fail++; };
        t("pure black (0,0,0)", Make(w,h,(x,y)=>0), true);
        t("near black (Y=5)", Make(w,h,(x,y)=>5), true);
        t("dark gradients 0..20 (meanY~10, not >99% dark)", Make(w,h,(x,y)=>(x+y)%21), false);
        t("mostly black 99.5% (one white pixel = 0.04%)", Make(w,h,(x,y)=> (x==32&&y==18)?200:3), true);
        t("normal desktop (Y=128)", Make(w,h,(x,y)=>128), false);
        t("bright gradient 30..200", Make(w,h,(x,y)=>30+((x*4+y*2)%170)), false);
        t("normal 255", Make(w,h,(x,y)=>255), false);
        Console.WriteLine(fail==0 ? "ALL 7 SAMPLES PASS" : fail + " FAILED"); return fail==0?0:1;
    }
}
