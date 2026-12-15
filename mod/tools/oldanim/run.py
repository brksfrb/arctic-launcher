"""1.7 Animations check: held-item pose screenshots of vanilla 1.7.10 or Arctic 1.8.9, to compare side by side.

    W=<work dir> python3 run.py <1.7.10|1.8.9> <label> <outdir> [--jar arctic-mod.jar] [--on] [--no-perf]
                                 [--root froot] [--mods OptiFine.jar,...]
                                 [--only sword,bow,eat,rod,items,third,hurt,punch,drop] [--cfg key=json,...]

Each run starts a flat offline server and one client under its own Xvfb, gives the player a fixed set of
items and drives real input with xdotool (hotbar keys, held mouse buttons, F5), saving one PNG per pose:
first person, third person from behind and from the front, hurt, attack held while blocking, a dropped
item. --on turns every 1.7 Animations option on in config/arctic.json; without it they are all off.

The work dir W holds (see setup1710.py for the vanilla parts):
    mc1710/            vanilla 1.7.10 client: client.jar, libraries, natives, assets, classpath.txt
    srv/<ver>/server.jar
    root/              a launcher data root prepared for 1.8.9 by the startup_bench example
                       (startup_bench <W>/root 1.8.9 --performance --command-out <W>/root/cmd.json)
--root names another prepared root under W (a Forge one, say), --mods adds jars to its mods folder.
Only one 1.8.9 run per root at a time: they share its game folder. The game command line (it holds the
session token) is never printed. sheet.sh lays shots from several runs out in rows.
"""
import json, os, shutil, signal, subprocess, sys, time

W = os.environ["W"]
JAVA = W + "/root/runtimes/jre-legacy/bin/java"
NAME = "StartupOffline"
SIZE = (1280, 720)
ITEMS = ["diamond_sword", "bow", "golden_apple", "fishing_rod", "stone", "diamond_pickaxe", "torch", "potion", "iron_chestplate"]


def free_display():
    for n in range(870, 900):
        if not os.path.exists("/tmp/.X11-unix/X%d" % n) and not os.path.exists("/tmp/.X%d-lock" % n):
            return n
    raise SystemExit("no free display")


def main():
    ver, label, out = sys.argv[1], sys.argv[2], sys.argv[3]
    args = sys.argv[4:]
    def opt(name):
        return args[args.index(name) + 1] if name in args else None
    only = set(opt("--only").split(",")) if opt("--only") else None
    os.makedirs(out, exist_ok=True)
    work = "%s/run/%s" % (W, label)
    shutil.rmtree(work, ignore_errors=True)
    os.makedirs(work)
    port = 25700 + (os.getpid() * 7 + int(time.time())) % 2000
    procs = []
    try:
        # --- server
        srv = work + "/srv"
        os.makedirs(srv)
        open(srv + "/eula.txt", "w").write("eula=true\n")
        open(srv + "/server.properties", "w").write(
            "online-mode=false\nlevel-type=FLAT\ngamemode=0\ndifficulty=0\nspawn-monsters=false\nspawn-animals=false\n"
            "spawn-npcs=false\ngenerate-structures=false\nserver-port=%d\nserver-ip=127.0.0.1\nview-distance=4\n"
            "spawn-protection=0\nallow-flight=true\nlevel-seed=1\nmotd=oldanim\n" % port)
        slog = open(work + "/server.log", "w")
        server = subprocess.Popen([JAVA, "-Xmx512M", "-jar", "%s/srv/%s/server.jar" % (W, ver), "nogui"], cwd=srv,
                                  stdin=subprocess.PIPE, stdout=slog, stderr=subprocess.STDOUT)
        procs.append(server)
        def slog_has(text, timeout):
            end = time.time() + timeout
            while time.time() < end:
                if text in open(work + "/server.log").read():
                    return True
                time.sleep(0.5)
            return False
        if not slog_has("Done (", 120):
            raise SystemExit("server did not start")
        def cmd(line):
            server.stdin.write((line + "\n").encode())
            server.stdin.flush()
        # --- display
        disp = free_display()
        env = dict(os.environ, DISPLAY=":%d" % disp, LIBGL_ALWAYS_SOFTWARE="1")
        xv = subprocess.Popen(["Xvfb", ":%d" % disp, "-screen", "0", "%dx%dx24" % SIZE, "-nolisten", "tcp"],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        procs.append(xv)
        time.sleep(1.5)
        def xdo(*a):
            subprocess.run(["xdotool", *a], env=env, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        xdo("mousemove", str(SIZE[0] // 2), str(SIZE[1] // 2))
        # --- client
        options = ("pauseOnLostFocus:false\nfov:0.0\nguiScale:2\nbobView:false\nrenderDistance:4\nparticles:2\nclouds:false\n"
                   "fancyGraphics:true\nao:2\nmaxFps:60\nenableVsync:false\nsoundCategory_master:0.0\nlang:en_US\n"
                   "skipMultiplayerWarning:true\nheldItemTooltips:false\n")
        if ver == "1.7.10":
            game = work + "/game"
            os.makedirs(game)
            open(game + "/options.txt", "w").write(options)
            V = W + "/mc1710"
            command = [JAVA, "-Xmx1024M", "-Djava.library.path=" + V + "/natives", "-cp", open(V + "/classpath.txt").read(),
                       "net.minecraft.client.main.Main", "--username", NAME, "--version", "1.7.10", "--gameDir", game,
                       "--assetsDir", V + "/assets", "--assetIndex", "1.7.10", "--uuid", "8c9d2e515c7035319338ddc79f6a8b16",
                       "--accessToken", "0", "--userProperties", "{}", "--userType", "legacy"]
        else:
            root = W + "/" + (opt("--root") or "root")
            command = json.load(open(root + "/cmd.json"))
            game = command[command.index("--gameDir") + 1]
            open(game + "/options.txt", "w").write(options)
            mods = game + "/mods"
            if opt("--jar"):
                shutil.copyfile(opt("--jar"), mods + "/arctic-mod.jar")
            # --mods a.jar,b.jar: other mods to play with (OptiFine...); the ones from the last run are removed.
            for old in os.listdir(mods):
                if old.startswith("extra-"):
                    os.remove(mods + "/" + old)
            for extra in (opt("--mods") or "").split(","):
                if extra:
                    shutil.copyfile(extra, mods + "/extra-" + os.path.basename(extra))
            keep = root + "/polarium-arctic.jar"
            if os.path.exists(mods + "/polarium-arctic.jar") and not os.path.exists(keep):
                shutil.copyfile(mods + "/polarium-arctic.jar", keep)
            if "--no-perf" in args:
                if os.path.exists(mods + "/polarium-arctic.jar"):
                    os.remove(mods + "/polarium-arctic.jar")
            elif os.path.exists(keep) and not os.path.exists(mods + "/polarium-arctic.jar"):
                shutil.copyfile(keep, mods + "/polarium-arctic.jar")
            on = "--on" in args
            cfg = {k: on for k in ("oldBlockHit", "oldUseSwing", "oldBow", "oldSneak", "oldItemPosition", "oldThirdPerson", "oldRedArmor")}
            for kv in (opt("--cfg") or "").split(","):
                if kv:
                    k, v = kv.split("=")
                    cfg[k] = json.loads(v)
            os.makedirs(game + "/config", exist_ok=True)
            for f in ("arctic.json", "arctic.json.bak"):
                if os.path.exists(game + "/config/" + f):
                    os.remove(game + "/config/" + f)
            open(game + "/config/arctic.json", "w").write(json.dumps(cfg))
            for i, a in enumerate(command):
                if a in ("--width", "--height"):
                    command[i + 1] = str(SIZE[0] if a == "--width" else SIZE[1])
        if "--width" not in command:
            command += ["--width", str(SIZE[0]), "--height", str(SIZE[1])]
        command += ["--server", "127.0.0.1", "--port", str(port)]
        clog = open(work + "/client.log", "w")
        client = subprocess.Popen(command, cwd=game, env=env, stdout=clog, stderr=subprocess.STDOUT)
        procs.append(client)
        joined = False
        for _ in range(480):
            if "joined the game" in open(work + "/server.log").read():
                joined = True
                break
            if client.poll() is not None:
                raise SystemExit("client exited before joining (code %s): see %s/client.log" % (client.returncode, work))
            time.sleep(0.5)
        if not joined:
            raise SystemExit("client did not join")
        time.sleep(10)
        for c in ("gamerule doDaylightCycle false", "time set 6000", "weather clear", "clear " + NAME,
                  "tp %s 0.5 4 0.5" % NAME):
            cmd(c)
        time.sleep(3)   # the chunk at the new place must be loaded, or 1.7.10 drops nothing
        xdo("windowfocus", subprocess.run(["xdotool", "search", "--name", "Minecraft"], env=env, capture_output=True, text=True).stdout.split()[0])
        for item in ITEMS:
            cmd("give %s minecraft:%s 1" % (NAME, item))
        cmd("give %s minecraft:arrow 64" % NAME)
        time.sleep(1.5)
        xdo("mousedown", "1"); xdo("mouseup", "1")   # the first click only takes the pointer
        xdo("keydown", "w"); time.sleep(0.8); xdo("keyup", "w"); time.sleep(0.5)
        cmd("tp %s 0.5 4 0.5" % NAME)
        time.sleep(3)
        n = [0]
        if os.environ.get("HOLD"):
            # Leave the game up for this many seconds to poke at it by hand (the display is in <work>/hold).
            open(work + "/hold", "w").write("%d" % disp)
            time.sleep(int(os.environ["HOLD"]))
            return
        def shot(name):
            n[0] += 1
            subprocess.run(["import", "-display", ":%d" % disp, "-window", "root", "%s/%s.png" % (out, name)], env=env, check=False)
        def burst(name, count):
            for i in range(count):
                shot("%s_%d" % (name, i))
        def key(k, wait=1.3):
            xdo("key", k)
            time.sleep(wait)
        def want(name):
            return only is None or name in only
        def use_poses(prefix):
            if want("sword"):
                key("1")
                shot(prefix + "sword_idle")
                xdo("mousedown", "3"); time.sleep(0.7)
                shot(prefix + "sword_block")
                xdo("mouseup", "3"); time.sleep(0.4)
                # block-hit: hit, then block at once; the swing runs on inside the block
                xdo("mousedown", "1"); xdo("mouseup", "1"); xdo("mousedown", "3")
                burst(prefix + "sword_blockhit", 3)
                time.sleep(0.5)
                xdo("mouseup", "3"); time.sleep(0.4)
                xdo("mousedown", "1"); xdo("mouseup", "1")
                burst(prefix + "sword_swing", 3)
                time.sleep(0.5)
            if want("bow"):
                key("2")
                shot(prefix + "bow_idle")
                xdo("mousedown", "3"); time.sleep(0.25)
                shot(prefix + "bow_pull_early")
                time.sleep(1.6)
                shot(prefix + "bow_pull_full")
                xdo("mouseup", "3"); time.sleep(0.8)
            if want("eat"):
                key("3")
                shot(prefix + "apple_idle")
                xdo("mousedown", "3"); time.sleep(0.35)
                burst(prefix + "apple_eat", 4)
                time.sleep(1.5)
                xdo("mouseup", "3"); time.sleep(0.5)
                cmd("give %s minecraft:golden_apple 1" % NAME)
            if want("rod"):
                key("4")
                shot(prefix + "rod_idle")
                xdo("mousedown", "3"); xdo("mouseup", "3"); time.sleep(1.5)
                shot(prefix + "rod_cast")
                xdo("mousedown", "3"); xdo("mouseup", "3"); time.sleep(0.8)
            if want("items"):
                key("5"); shot(prefix + "stone_idle")
                key("6"); shot(prefix + "pickaxe_idle")
                key("7"); shot(prefix + "torch_idle")
                key("8"); shot(prefix + "potion_idle")
                xdo("mousedown", "3"); time.sleep(0.6)
                shot(prefix + "potion_drink")
                xdo("mouseup", "3"); time.sleep(0.4)
        use_poses("fp_")
        if want("third"):
            key("F5", 0.6)
            use_poses("back_")
            key("1")
            xdo("keydown", "shift"); time.sleep(0.6)
            shot("back_sword_sneak")
            xdo("keyup", "shift"); time.sleep(0.4)
            key("F5", 0.6)
            use_poses("front_")
            if want("hurt"):
                key("9")
                xdo("mousedown", "3"); xdo("mouseup", "3"); time.sleep(0.6)   # wear the chestplate
                key("1")
                cmd("effect %s 7 1 0" % NAME)
                time.sleep(0.12)
                burst("front_sword_hurt", 4)
            key("F5", 0.6)
        if want("punch"):
            # blocking, then attack held on the ground: 1.7 goes on swinging
            key("1")
            xdo("mousemove_relative", "--", "0", "250"); time.sleep(0.6)
            xdo("mousedown", "3"); time.sleep(0.5)
            xdo("mousedown", "1"); time.sleep(0.25)
            for i in range(8):
                time.sleep(0.037 * i)
                shot("fp_block_punch_%d" % i)
            xdo("mouseup", "1"); xdo("mouseup", "3"); time.sleep(0.4)
            xdo("mousemove_relative", "--", "0", "-250"); time.sleep(0.4)
        if want("drop"):
            key("6"); key("q", 0.3)
            xdo("mousemove_relative", "--", "0", "170"); time.sleep(1.5)
            shot("drop_pickaxe")
            xdo("mousemove_relative", "--", "0", "-170"); time.sleep(0.4)
        print("shots", n[0])
    finally:
        for p in reversed(procs):
            try:
                p.send_signal(signal.SIGTERM)
            except Exception:
                pass
        time.sleep(2)
        for p in procs:
            try:
                p.kill()
            except Exception:
                pass


main()
