#!/bin/bash
# 质量测试：一段含术语同音误写的语料，检查纠正是否到位
U=${1:-http://127.0.0.1:1239}
curl -s --max-time 300 "$U/v1/chat/completions" -H "Content-Type: application/json" -d '{
 "messages":[
  {"role":"system","content":"你是逐字稿整理助手，把口语转写成书面稿，保留行首[HH:MM]与[说话人N]标签，专业术语原样保留，同音误写要纠正。"},
  {"role":"user","content":"[10:02] [说话人85] 嗯，那个，我们那个网关呢，就是你要先把它加到阿卡拉 Home 里头，然后然后再同步到 HA。\n[10:03] [说话人85] 那个凯恩克斯的模块呢，你要用四八五的线接到继电器上面，然后再配一下马特。\n[10:05] [说话人168] 米加那边的场景要跟 home assistant 联动一下，用紫蜂的网关。"}
 ],
 "max_tokens":400,"temperature":0.3}' | python3 -c "
import sys, json, time
d = json.load(sys.stdin)
c = d.get('choices',[{}])[0].get('message',{}).get('content','')
u = d.get('usage',{}); t = d.get('timings',{})
print(f\"tokens {u.get('prompt_tokens')}→{u.get('completion_tokens')}\")
if t: print(f\"decode {t.get('predicted_per_second',0):.1f} tok/s\")
print('--- 输出 ---'); print(c)
CHECK = {'Aqara':'Aqara','KNX':'KNX','RS485':'RS485','Matter':'Matter','米家':'米家','Home Assistant':'Home Assistant','Zigbee':'Zigbee'}
ok = sum(1 for k in CHECK if k in c)
print(f'--- 术语纠正 {ok}/7 ---')
"
