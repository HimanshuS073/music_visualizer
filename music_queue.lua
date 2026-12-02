local Queue = {}
Queue.__index = Queue

function Queue.new()
    return setmetatable({manual={}, suggestions={}, recent={}, dismissed={}}, Queue)
end

function Queue:start(song, source)
    self.current = song
    self.source, self.choice_source = source, nil
    self.suggestions, self.dismissed = {}, {}
    self.waiting, self.ended, self.request = false, false, nil
    table.insert(self.recent, song.video_id)
    if #self.recent > 20 then table.remove(self.recent, 1) end
end

function Queue:accept(id, songs, done)
    if id ~= self.request then return false end
    self.waiting = not done
    if songs then
        self.suggestions = {}
        local seen = {}
        for _, song in ipairs(songs) do
            if (not self.current or song.video_id ~= self.current.video_id)
               and not self.dismissed[song.video_id] and not seen[song.video_id] then
                seen[song.video_id] = true
                table.insert(self.suggestions, song)
            end
        end
    end
    return true
end

function Queue:next()
    for _, song in ipairs(self.manual) do
        if not self.current or song.video_id ~= self.current.video_id then return song end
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
        if not self.current or song.video_id ~= self.current.video_id then return song end
    end
    if autoplay and #self.suggestions > 0 then
        return table.remove(self.suggestions, 1), self.current
    end
end

return Queue
