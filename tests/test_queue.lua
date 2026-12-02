local Queue = require("music_queue")
local queue = Queue.new()
local a = {video_id="r7qovpFAGrQ"}
local b = {video_id="BBBBBBBBBBB"}
local c = {video_id="YnopHCL1Jk8"}
local d = {video_id="DDDDDDDDDDD"}

queue:start(a)
queue.request = 1
assert(queue:accept(1, {a, b, b}, false))
assert(#queue.suggestions == 1 and queue.suggestions[1] == b)
assert(queue:skip_suggestion() == b)
assert(queue:skip_suggestion() == nil)
assert(queue:accept(1, {b, d}, true))
assert(queue:next() == d)
queue.manual = {a, c}
queue.ended = true
assert(queue:next() == c)
assert(queue:advance(true) == c)
queue:start(c)
queue.request = 2
assert(not queue:accept(1, {b}, true))
assert(queue:accept(2, {a, c, d, d}, true))
assert(#queue.suggestions == 1)
assert(not queue:accept(2, {b}, true))
assert(queue:next() == d)
assert(queue:advance(true) == nil)
queue.ended = true
assert(queue:advance(false) == nil)
local song, source = queue:advance(true)
assert(song == d and source == c)
queue:start(d, source)
assert(queue.source == c)
queue.request = 3
assert(queue:accept(3, nil, true))
assert(queue.current == d and not queue.waiting)
local current = {video_id="current", title="My Song"}
local reupload = {video_id="reupload", title="Singer — My Song (Official Lyric Video)"}
queue:start(current)
queue.request = 4
assert(queue:accept(4, {current, reupload, {video_id="pipe", title="Singer - My Song | Official Video"}}, false))
queue.ended = true
assert(#queue.suggestions == 0 and queue:next() == nil and queue:advance(true) == nil)
assert(queue:accept(4, {reupload, b}, true))
assert(queue:next() == b and queue:advance(true) == b)
queue:start({video_id="playing", title="Fly Project - Toca Toca | Official Music Video"})
queue.request = 5
assert(queue:accept(5, {
    {video_id="amv", title="Toca Toca [amv] -(Naruto Version) Anime |Official Music Video"},
    {video_id="edit", title="Toca Toca (Radio Edit)"},
    {video_id="other", title="Toca"},
}, true))
queue.ended = true
assert(#queue.suggestions == 1 and queue:next().video_id == "other")
assert(queue:advance(true).video_id == "other")
print("Queue checks passed.")
