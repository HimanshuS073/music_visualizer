local Queue = {}
Queue.__index = Queue

local function title_keys(song)
    local title = (song.title or ""):lower():gsub("–", "-"):gsub("—", "-")
    title = title:gsub("%s*[%[(]%s*amv%s*[%])].*$", "")
    for _, label in ipairs({"official music video", "official lyric video", "official video",
                            "official audio", "lyric video", "music video", "lyrics", "audio",
                            "radio edit", "extended mix", "extended version", "hd", "4k"}) do
        title = title:gsub("[%[(]%s*" .. label .. "%s*[%])]", "")
        title = title:gsub("%s+[-|]?%s*" .. label .. "%s*$", "")
    end
    local function key(value) return (value:gsub("[%s%p]", "")) end
    local full = key(title)
    local tail = key(title:match("%s+[-|]%s+(.+)") or title)
    return full, tail
end

local function different_song(current, candidate)
    if not current then return true end
    if current.video_id == candidate.video_id then return false end
    local a, b = title_keys(current)
    local c, d = title_keys(candidate)
    return a == "" or c == "" or (a ~= c and a ~= d and b ~= c and b ~= d)
end

function Queue.new()
    return setmetatable({manual={}, suggestions={}, recent={}, dismissed={}}, Queue)
end

function Queue:start(song, source)
    if not source then self.fallback = nil end
    self.failed = false
    self.current = song
    self.source, self.choice_source = source, nil
    self.suggestions, self.dismissed = {}, {}
    self.waiting, self.ended, self.request = false, false, nil
    for i, id in ipairs(self.recent) do
        if id == song.video_id then
            table.remove(self.recent, i)
            break
        end
    end
    table.insert(self.recent, song.video_id)
    if #self.recent > 20 then table.remove(self.recent, 1) end
end

function Queue:accept(id, songs, done)
    if not self.request or id ~= self.request then return false end
    self.waiting = not done
    if done then self.request = nil end
    if songs then
        self.suggestions = {}
        local seen = {}
        for _, video_id in ipairs(self.recent) do seen[video_id] = true end
        for _, song in ipairs(songs) do
            if song.video_id and different_song(self.current, song) and not self.dismissed[song.video_id] and not seen[song.video_id] then
                seen[song.video_id] = true
                table.insert(self.suggestions, song)
            end
        end
    end
    return true
end

function Queue:fail()
    if self.ended then return end
    self.ended, self.failed = true, true
    self.request, self.waiting = nil, false
    self.suggestions = {}
    for _, song in ipairs(self.fallback or {}) do
        if different_song(self.current, song) then
            table.insert(self.suggestions, song)
        end
    end
    self.fallback = nil
end

function Queue:next()
    for _, song in ipairs(self.manual) do
        if different_song(self.current, song) then return song end
    end
    return self.suggestions[1]
end

function Queue:skip_suggestion()
    local song = table.remove(self.suggestions, 1)
    if song then self.dismissed[song.video_id] = true end
    return song
end

function Queue:advance(autoplay)
    if not self.ended then return end
    while #self.manual > 0 do
        local song = table.remove(self.manual, 1)
        if different_song(self.current, song) then return song end
    end
    if autoplay and #self.suggestions > 0 then
        local song = table.remove(self.suggestions, 1)
        self.fallback = self.suggestions
        return song, self.failed and self.source or self.current
    end
end

return Queue
