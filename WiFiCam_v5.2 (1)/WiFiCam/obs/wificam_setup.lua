-- WiFiCam untuk OBS (script v2)
-- OBS > Tools > Scripts > (+) pilih file ini, isi IP HP, lalu klik "Buat / perbarui sumber".
-- Script ini hanya membuat / memperbarui SATU Media Source (ffmpeg_source) RTSP di scene aktif, dan (opsional)
-- memulihkan sumber itu kalau berhenti. Tidak mengunduh atau menjalankan program lain, tidak menyentuh sumber lain.
obs = obslua

local SCRIPT_ID = "WiFiCam"
local cfg = nil
local watch_ended_ticks = 0
local watch_last_restart = 0

-- timeout (mikrodetik) adalah opsi demuxer RTSP FFmpeg: koneksi yang diam lebih lama dari ini dianggap putus,
-- lalu OBS otomatis menyambung ulang sesuai reconnect_delay_sec. Tanpa ini koneksi setengah-mati bisa menggantung.
local MODES = {
  low      = { buffering = 0, opts = "rtsp_transport=tcp timeout=5000000 fflags=nobuffer flags=low_delay analyzeduration=0 probesize=32" },
  balanced = { buffering = 1, opts = "rtsp_transport=tcp timeout=5000000 fflags=nobuffer flags=low_delay" },
  stable   = { buffering = 2, opts = "rtsp_transport=tcp timeout=8000000" },
}

local function log(msg)  obs.script_log(obs.LOG_INFO,    SCRIPT_ID .. ": " .. msg) end
local function warn(msg) obs.script_log(obs.LOG_WARNING, SCRIPT_ID .. ": " .. msg) end

function script_description()
  return "Buat atau perbarui sumber WiFiCam (RTSP) di scene aktif dengan setting latensi rendah, " ..
         "dan pulihkan otomatis kalau sumber berhenti.\n" ..
         "Mode Stabil cocok untuk WiFi ramai. Delay video yang tetap bisa disamakan lewat Sync Offset di sumber audio."
end

function script_defaults(s)
  obs.obs_data_set_default_string(s, "name", "WiFiCam 1")
  obs.obs_data_set_default_int(s, "port", 8554)
  obs.obs_data_set_default_string(s, "mode", "balanced")
  obs.obs_data_set_default_bool(s, "hw", false)
  obs.obs_data_set_default_bool(s, "auto", true)
end

-- ---------------------------------------------------------------- validasi

local function trim(s) return (s:gsub("^%s+", ""):gsub("%s+$", "")) end

-- IPv4 atau nama host sederhana. Mengembalikan nilai bersih atau nil + alasan.
local function validate_host(raw)
  local h = trim(raw or "")
  if h == "" then return nil, "isi IP HP dulu" end
  if h:find("[%s/\\:@]") then return nil, "IP/host tidak valid (jangan sertakan rtsp:// atau port)" end
  local a, b, c, d = h:match("^(%d+)%.(%d+)%.(%d+)%.(%d+)$")
  if a then
    for _, v in ipairs({ tonumber(a), tonumber(b), tonumber(c), tonumber(d) }) do
      if v > 255 then return nil, "alamat IP tidak valid: " .. h end
    end
    return h
  end
  if h:match("^[%w%-%.]+$") then return h end
  return nil, "IP/host tidak valid: " .. h
end

local function valid_name(raw)
  local n = trim(raw or "")
  if n == "" then return nil, "isi nama sumber" end
  return n
end

-- ---------------------------------------------------------------- buat / perbarui

local function build_settings(host, port, mode, hw)
  local d = obs.obs_data_create()
  obs.obs_data_set_bool(d, "is_local_file", false)
  obs.obs_data_set_string(d, "input", string.format("rtsp://%s:%d/live", host, port))
  obs.obs_data_set_string(d, "input_format", "")
  obs.obs_data_set_string(d, "ffmpeg_options", mode.opts)
  obs.obs_data_set_int(d, "buffering_mb", mode.buffering)
  obs.obs_data_set_int(d, "reconnect_delay_sec", 1)
  obs.obs_data_set_bool(d, "hw_decode", hw)
  obs.obs_data_set_bool(d, "restart_on_activate", false)
  obs.obs_data_set_bool(d, "close_when_inactive", false)
  obs.obs_data_set_bool(d, "clear_on_media_end", false)
  return d
end

local function do_apply()
  if cfg == nil then warn("pengaturan belum siap, coba lagi."); return false end

  local host, herr = validate_host(obs.obs_data_get_string(cfg, "ip"))
  if not host then warn(herr); return false end
  local name, nerr = valid_name(obs.obs_data_get_string(cfg, "name"))
  if not name then warn(nerr); return false end
  local port = obs.obs_data_get_int(cfg, "port")
  if port < 1024 or port > 65535 then warn("port harus 1024-65535"); return false end
  local mode = MODES[obs.obs_data_get_string(cfg, "mode")] or MODES.balanced

  local d = build_settings(host, port, mode, obs.obs_data_get_bool(cfg, "hw"))
  local ok = false

  local src = obs.obs_get_source_by_name(name)
  if src ~= nil then
    -- Jangan menimpa sumber lain milik pengguna yang kebetulan bernama sama.
    local kind = obs.obs_source_get_id(src)
    if kind ~= "ffmpeg_source" then
      warn("sumber '" .. name .. "' sudah ada tetapi bukan Media Source (" .. tostring(kind) .. "). Pakai nama lain.")
    else
      obs.obs_source_update(src, d)
      log("sumber '" .. name .. "' diperbarui -> rtsp://" .. host .. ":" .. port .. "/live")
      ok = true
    end
    obs.obs_source_release(src)
  else
    local scene_src = obs.obs_frontend_get_current_scene()
    if scene_src == nil then
      warn("tidak ada scene aktif. Buat/pilih scene dulu, lalu klik tombol lagi.")
    else
      local scene = obs.obs_scene_from_source(scene_src)
      if scene == nil then
        warn("scene aktif bukan scene biasa (mungkin group). Pilih scene lain.")
      else
        local newsrc = obs.obs_source_create("ffmpeg_source", name, d, nil)
        if newsrc == nil then
          warn("gagal membuat Media Source (ffmpeg_source tidak tersedia di OBS ini?).")
        else
          local item = obs.obs_scene_add(scene, newsrc)
          if item == nil then
            warn("sumber dibuat tapi gagal ditambahkan ke scene.")
          else
            log("sumber '" .. name .. "' dibuat di scene aktif -> rtsp://" .. host .. ":" .. port .. "/live")
            ok = true
          end
          obs.obs_source_release(newsrc)
        end
      end
      obs.obs_source_release(scene_src)
    end
  end
  obs.obs_data_release(d)
  return ok
end

local function apply()
  local ok, res = pcall(do_apply)
  if not ok then warn("error tak terduga: " .. tostring(res)); return false end
  return res
end

-- ---------------------------------------------------------------- pemulihan otomatis

local function restart_now(reason)
  local name = trim(obs.obs_data_get_string(cfg, "name") or "")
  if name == "" then return false end
  local src = obs.obs_get_source_by_name(name)
  if src == nil then return false end
  local restarted = false
  if obs.obs_source_get_id(src) == "ffmpeg_source" then
    obs.obs_source_media_restart(src)
    restarted = true
    log("sumber '" .. name .. "' di-restart (" .. reason .. ").")
  end
  obs.obs_source_release(src)
  return restarted
end

-- OBS sudah menyambung ulang sendiri (reconnect_delay_sec). Watchdog ini hanya bertindak kalau sumber tetap
-- berhenti/error lebih dari ~15 detik, supaya tidak perlu hapus dan buat ulang sumber secara manual.
local function watchdog()
  if cfg == nil or not obs.obs_data_get_bool(cfg, "auto") then watch_ended_ticks = 0; return end
  local name = trim(obs.obs_data_get_string(cfg, "name") or "")
  if name == "" then return end
  local src = obs.obs_get_source_by_name(name)
  if src == nil then watch_ended_ticks = 0; return end
  local is_ours = obs.obs_source_get_id(src) == "ffmpeg_source"
  local state = is_ours and obs.obs_source_media_get_state(src) or nil
  obs.obs_source_release(src)
  if not is_ours then return end

  local bad = (state == obs.OBS_MEDIA_STATE_ENDED) or (state == obs.OBS_MEDIA_STATE_STOPPED)
           or (state == obs.OBS_MEDIA_STATE_ERROR)
  if bad then
    watch_ended_ticks = watch_ended_ticks + 1
    local now = os.time()
    if watch_ended_ticks >= 5 and (now - watch_last_restart) >= 15 then -- 5 tick x 3 detik
      watch_last_restart = now
      watch_ended_ticks = 0
      restart_now("berhenti > 15 detik")
    end
  else
    watch_ended_ticks = 0
  end
end

local function watchdog_cb()
  local ok, e = pcall(watchdog)
  if not ok then warn("watchdog: " .. tostring(e)) end
end

function script_load(settings)
  obs.timer_add(watchdog_cb, 3000)
end

function script_update(s) cfg = s end

function script_unload()
  obs.timer_remove(watchdog_cb)
end

function script_properties()
  local p = obs.obs_properties_create()
  obs.obs_properties_add_text(p, "ip", "IP HP (lihat di app)", obs.OBS_TEXT_DEFAULT)
  obs.obs_properties_add_int(p, "port", "Port", 1024, 65535, 1)
  obs.obs_properties_add_text(p, "name", "Nama sumber", obs.OBS_TEXT_DEFAULT)
  local list = obs.obs_properties_add_list(p, "mode", "Mode", obs.OBS_COMBO_TYPE_LIST, obs.OBS_COMBO_FORMAT_STRING)
  obs.obs_property_list_add_string(list, "Seimbang (disarankan)", "balanced")
  obs.obs_property_list_add_string(list, "Latensi rendah", "low")
  obs.obs_property_list_add_string(list, "Stabil (WiFi ramai)", "stable")
  obs.obs_properties_add_bool(p, "hw", "Hardware decoding (disarankan untuk HEVC)")
  obs.obs_properties_add_bool(p, "auto", "Pulihkan otomatis kalau sumber berhenti")
  obs.obs_properties_add_button(p, "apply", "Buat / perbarui sumber", function() return apply() end)
  obs.obs_properties_add_button(p, "restart", "Restart sumber sekarang", function()
    if cfg == nil then return false end
    local ok = pcall(restart_now, "manual")
    return ok
  end)
  return p
end
