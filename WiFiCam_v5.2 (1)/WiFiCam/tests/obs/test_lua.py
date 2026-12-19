"""Tes script OBS wificam_setup.lua dengan OBS API tiruan (lupa = Lua 5.4 di Python)."""
import sys
from lupa import LuaRuntime

SCRIPT = sys.argv[1] if len(sys.argv) > 1 else "../../obs/wificam_setup.lua"

MOCK = r'''
local M = {}
M.log = {}; M.sources = {}; M.timers = {}
M.scene = {items = {}, refs = 0}
M.current_scene = M.scene
M.LOG_INFO = 300; M.LOG_WARNING = 200
M.OBS_TEXT_DEFAULT = 0; M.OBS_COMBO_TYPE_LIST = 2; M.OBS_COMBO_FORMAT_STRING = 3
M.OBS_MEDIA_STATE_NONE = 0; M.OBS_MEDIA_STATE_PLAYING = 1; M.OBS_MEDIA_STATE_OPENING = 2
M.OBS_MEDIA_STATE_BUFFERING = 3; M.OBS_MEDIA_STATE_PAUSED = 4; M.OBS_MEDIA_STATE_STOPPED = 5
M.OBS_MEDIA_STATE_ENDED = 6; M.OBS_MEDIA_STATE_ERROR = 7
function M.script_log(l, m) table.insert(M.log, {l, m}) end
function M.timer_add(fn, ms) M.timers[fn] = ms end
function M.timer_remove(fn) M.timers[fn] = nil end
function M.obs_data_create() return {} end
function M.obs_data_release(d) end
function M.obs_data_set_string(d, k, v) d[k] = v end
function M.obs_data_set_int(d, k, v) d[k] = v end
function M.obs_data_set_bool(d, k, v) d[k] = v end
function M.obs_data_set_default_string(d, k, v) if d[k] == nil then d[k] = v end end
function M.obs_data_set_default_int(d, k, v) if d[k] == nil then d[k] = v end end
function M.obs_data_set_default_bool(d, k, v) if d[k] == nil then d[k] = v end end
function M.obs_data_get_string(d, k) return d[k] or "" end
function M.obs_data_get_int(d, k) return d[k] or 0 end
function M.obs_data_get_bool(d, k) return d[k] or false end
function M.obs_get_source_by_name(n) local s = M.sources[n]; if s then s.refs = s.refs + 1 end; return s end
function M.obs_source_release(s) if s then s.refs = s.refs - 1 end end
function M.obs_source_get_id(s) return s.id end
function M.obs_source_update(s, d) for k, v in pairs(d) do s.settings[k] = v end; s.updates = s.updates + 1 end
function M.obs_source_create(id, name, d, h)
  if M.fail_create then return nil end
  local s = {id = id, name = name, settings = {}, state = M.OBS_MEDIA_STATE_PLAYING, refs = 1, restarts = 0, updates = 0}
  for k, v in pairs(d) do s.settings[k] = v end
  M.sources[name] = s; return s
end
function M.obs_source_media_get_state(s) return s.state end
function M.obs_source_media_restart(s) s.restarts = s.restarts + 1 end
function M.obs_frontend_get_current_scene() local c = M.current_scene; if c then c.refs = c.refs + 1 end; return c end
function M.obs_scene_from_source(s) if s.is_group then return nil end; return s end
function M.obs_scene_add(scene, src) if M.fail_add then return nil end; table.insert(scene.items, src); return {} end
function M.obs_properties_create() return {buttons = {}} end
function M.obs_properties_add_text(p, ...) return {} end
function M.obs_properties_add_int(p, ...) return {} end
function M.obs_properties_add_bool(p, ...) return {} end
function M.obs_properties_add_list(p, ...) return {} end
function M.obs_property_list_add_string(l, ...) end
function M.obs_properties_add_button(p, id, label, cb) p.buttons[id] = cb end
return M
'''

results = []
def check(name, cond, detail=""):
    results.append(cond)
    print(("PASS " if cond else "FAIL ") + name + (" | " + detail if detail else ""))

def fresh():
    lua = LuaRuntime(unpack_returned_tuples=True)
    mock = lua.execute(MOCK)
    lua.globals().obslua = mock
    fake = {"t": 1000}
    lua.globals().os.time = lambda: fake["t"]
    lua.execute(open(SCRIPT).read())
    g = lua.globals()
    s = lua.table()
    g.script_defaults(s)
    s["ip"] = "192.168.1.27"
    g.script_update(s)
    g.script_load(s)
    props = g.script_properties()
    return lua, mock, g, s, props, fake

def warns(mock):
    return [v[2] for v in mock.log.values() if v[1] == 200]

# --- validasi IP / port / nama
ok_cases = ["192.168.1.27", " 192.168.1.27 ", "wificam.local", "10.0.0.5"]
bad_cases = ["", "rtsp://192.168.1.27", "999.1.1.1", "192.168.1.27:8554", "a b", "192.168.1.27/live"]
res_ok, res_bad = [], []
for ip in ok_cases:
    lua, mock, g, s, props, fake = fresh(); s["ip"] = ip; g.script_update(s)
    res_ok.append(bool(props.buttons["apply"]()))
for ip in bad_cases:
    lua, mock, g, s, props, fake = fresh(); s["ip"] = ip; g.script_update(s)
    res_bad.append(bool(props.buttons["apply"]()))
check("validasi IP: yang benar diterima", all(res_ok), str(res_ok))
check("validasi IP: yang salah ditolak tanpa error", not any(res_bad), str(res_bad))

lua, mock, g, s, props, fake = fresh(); s["port"] = 80; g.script_update(s)
check("port di luar 1024-65535 ditolak", not props.buttons["apply"]())

# --- buat sumber
lua, mock, g, s, props, fake = fresh()
r = props.buttons["apply"]()
src = mock.sources["WiFiCam 1"]
check("buat sumber di scene aktif", r and src is not None and src.id == "ffmpeg_source" and len(mock.scene["items"]) == 1)
st = src.settings
check("setting sumber benar", st["input"] == "rtsp://192.168.1.27:8554/live" and st["is_local_file"] is False and
      "rtsp_transport=tcp" in st["ffmpeg_options"] and "timeout=5000000" in st["ffmpeg_options"] and st["reconnect_delay_sec"] == 1,
      f'{st["input"]} | {st["ffmpeg_options"]} | buf={st["buffering_mb"]}')

# --- perbarui, bukan duplikat
s["mode"] = "low"; s["ip"] = "192.168.1.50"; g.script_update(s)
r = props.buttons["apply"]()
check("pembaruan memakai sumber yang sama (tidak ada duplikat)", r and src.updates == 1 and len(mock.scene["items"]) == 1 and
      src.settings["input"] == "rtsp://192.168.1.50:8554/live" and "probesize=32" in src.settings["ffmpeg_options"] and src.settings["buffering_mb"] == 0)
for mode, buf in (("stable", 2), ("balanced", 1)):
    s["mode"] = mode; g.script_update(s); props.buttons["apply"]()
    check(f"mode {mode}", src.settings["buffering_mb"] == buf and (("nobuffer" in src.settings["ffmpeg_options"]) == (mode != "stable")), src.settings["ffmpeg_options"])

# --- sumber lain dengan nama sama tidak boleh ditimpa
lua, mock, g, s, props, fake = fresh()
other = lua.eval("{id='color_source', name='WiFiCam 1', settings={color=123}, refs=1, restarts=0, updates=0}")
mock.sources["WiFiCam 1"] = other
r = props.buttons["apply"]()
check("tidak menimpa sumber non-Media Source", (not r) and other.updates == 0 and other.settings.color == 123 and other.refs == 1 and any("bukan Media Source" in w for w in warns(mock)))

# --- kondisi error OBS
lua, mock, g, s, props, fake = fresh(); mock.current_scene = None
check("tanpa scene aktif: tidak crash, return false", not props.buttons["apply"]() and len(warns(mock)) >= 1)
lua, mock, g, s, props, fake = fresh(); mock.fail_create = True
check("gagal membuat source: ditangani", not props.buttons["apply"]() and len(mock.sources) == 0)
lua, mock, g, s, props, fake = fresh(); mock.scene.is_group = True
check("scene tipe group ditolak", not props.buttons["apply"]())
lua, mock, g, s, props, fake = fresh(); mock.fail_add = True
check("gagal menambah ke scene ditangani, referensi dilepas", not props.buttons["apply"]() and mock.sources["WiFiCam 1"].refs == 0)
lua, mock, g, s, props, fake = fresh(); props.buttons["apply"]()
check("tidak ada kebocoran referensi (scene/source)", mock.scene.refs == 0 and mock.sources["WiFiCam 1"].refs == 0, f"scene.refs={mock.scene.refs} src.refs={mock.sources['WiFiCam 1'].refs}")

# --- watchdog
lua, mock, g, s, props, fake = fresh(); props.buttons["apply"]()
src = mock.sources["WiFiCam 1"]
tick = [k for k in mock.timers.keys()][0]
src.state = mock.OBS_MEDIA_STATE_ENDED
for i in range(4): tick()
check("watchdog: belum restart sebelum ~15 detik", src.restarts == 0)
tick(); check("watchdog: restart setelah 5 tick berhenti", src.restarts == 1)
for i in range(10): tick()
check("watchdog: jeda 15 detik mencegah restart beruntun", src.restarts == 1)
fake["t"] += 20
for i in range(5): tick()
check("watchdog: restart lagi setelah jeda", src.restarts == 2)
src.state = mock.OBS_MEDIA_STATE_PLAYING
for i in range(20): tick()
check("watchdog: tidak ada restart saat PLAYING", src.restarts == 2)
src.state = mock.OBS_MEDIA_STATE_ERROR
s["auto"] = False; g.script_update(s)
fake["t"] += 100
for i in range(20): tick()
check("watchdog: nonaktif kalau opsi dimatikan", src.restarts == 2)
s["auto"] = True; g.script_update(s)
other = lua.eval("{id='color_source', name='WiFiCam 1', settings={}, refs=1, restarts=0, updates=0, state=6}")
mock.sources["WiFiCam 1"] = other
fake["t"] += 100
for i in range(20): tick()
check("watchdog: tidak menyentuh source lain", other.restarts == 0)
# tombol restart manual
mock.sources["WiFiCam 1"] = src; src.state = mock.OBS_MEDIA_STATE_PLAYING
before = src.restarts
props.buttons["restart"]()
check("tombol restart manual", src.restarts == before + 1)
g.script_unload()
check("script_unload melepas timer", len([k for k in mock.timers.keys()]) == 0)

print("\nTOTAL:", sum(results), "/", len(results), "lulus")
sys.exit(0 if all(results) else 1)
