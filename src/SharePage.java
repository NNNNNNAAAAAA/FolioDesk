// SPDX-License-Identifier: EPL-1.0
/** No external assets or storage. Result paths are inserted only as text nodes. */
final class SharePage {
    private SharePage() {}
    static final String HTML =
        "<!doctype html>\n" +
        "<html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n" +
        "<title>FolioDesk · 共享搜索</title><link rel=\"stylesheet\" href=\"/app.css\"><script defer src=\"/app.js\"></script></head>\n" +
        "<body><main><header><span class=\"logo\" aria-hidden=\"true\"></span>FolioDesk <span class=\"badge\">只读共享</span></header>\n" +
        "<h1>查找共享文档</h1>\n" +
        "<p>按连续词组检索本机选定目录。仅显示文件信息，最多 50 项。</p>\n" +
        "<form id=\"search\" autocomplete=\"off\">\n" +
        "<label for=\"token\">本次访问码</label>\n" +
        "<input id=\"token\" autocomplete=\"off\" type=\"password\" maxlength=\"64\" required placeholder=\"从 FolioDesk 设置中心复制\">\n" +
        "<label for=\"term\">搜索内容</label>\n" +
        "<div class=\"field\"><input id=\"term\" autocomplete=\"off\" required minlength=\"2\" maxlength=\"128\" type=\"search\" placeholder=\"输入词组或文件名\"><button>搜索</button></div>\n" +
        "</form>\n" +
        "<div class=\"summary\"><span role=\"status\" id=\"status\">请输入访问码和关键词</span><button type=\"button\" class=\"link\" id=\"clear\">清除本页</button></div>\n" +
        "<ol id=\"results\"></ol>\n" +
        "<footer>FolioDesk 2.4 · 访问码仅在本次临时共享期间有效</footer></main></body></html>\n";
    static final String CSS =
        ":root{color-scheme:light dark;--paper:#fff;--bg:#f4f6fb;--fg:#152437;--secondary:#50627a;--line:#dce4ef;--accent:#245dd5;--tag:#e4edff}\n" +
        "@media(prefers-color-scheme:dark){:root{--paper:#1d2738;--bg:#101722;--fg:#e8eef9;--secondary:#acbed7;--line:#35445d;--accent:#98baff;--tag:#273f64}}\n" +
        "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.6 \"Segoe UI\",\"Microsoft YaHei UI\",sans-serif}main{max-width:760px;margin:auto;padding:36px 20px}\n" +
        "header,.field,.summary,li{display:flex;align-items:center;gap:12px}header{font-weight:700;font-size:21px}\n" +
        ".logo{position:relative;background:#285fd2;width:34px;height:34px;border-radius:10px}\n" +
        ".logo:before{content:\"\";position:absolute;inset:7px 11px 11px 7px;border:2px solid white;border-radius:50%}\n" +
        ".logo:after{content:\"\";position:absolute;top:23px;left:19px;width:9px;height:2px;background:white;transform:rotate(45deg)}\n" +
        ".badge{color:var(--accent);background:var(--tag);padding:3px 11px;border-radius:20px;font-size:12px;margin-left:auto}\n" +
        "h1{font-size:clamp(26px,5vw,36px);margin:38px 0 0;letter-spacing:-.03em}\n" +
        "p,small,footer,.summary{color:var(--secondary);font-size:14px}p{margin:6px 0 22px}\n" +
        "form,li{border:1px solid var(--line);border-radius:16px;background:var(--paper);padding:22px}\n" +
        "input,button{font:inherit;border:1px solid var(--line);border-radius:10px;padding:11px 14px;min-width:0}\n" +
        "input{display:block;width:100%;background:var(--bg);color:var(--fg)}\n" +
        ":focus-visible{outline:2px solid var(--accent);outline-offset:2px}\n" +
        "label{display:block;margin:0 0 7px;font-size:14px;font-weight:600}\n" +
        "#token{margin-bottom:18px}button{background:#245dd5;border-color:transparent;color:#fff;cursor:pointer;flex:none;font-weight:600;padding-inline:24px}\n" +
        "button:disabled{opacity:.55}.link{color:var(--accent);background:none;padding:6px 0;font-size:14px}\n" +
        ".summary{justify-content:space-between;margin-top:18px}ol{list-style:none;padding:0;margin:6px 0}\n" +
        "li{padding:16px 18px;align-items:flex-start;flex-direction:column;gap:4px;margin-bottom:8px;overflow-wrap:anywhere}\n" +
        "li small{font-size:13px}footer{margin-top:32px;text-align:center;font-size:12px}\n" +
        "@media(max-width:480px){form{padding:16px}.field{gap:7px}button{padding-inline:16px}}\n";
    static final String JS =
        "'use strict';\n" +
        "const byId=id=>document.getElementById(id);\n" +
        "const form=byId('search'),token=byId('token'),term=byId('term'),statusLine=byId('status'),list=byId('results'),submit=form.querySelector('button');\n" +
        "const messages={400:'请输入 2 到 128 个字符，包含文字或数字。',401:'访问码有误，请重新输入。',403:'本次共享不可用。',429:'查询较频繁，请稍后重试。',503:'主机正在搜索或更新，请稍后重试。',504:'查询超时，请换一个更具体的词组。'};\n" +
        "let active=null;\n" +
        "function reset(){\n" +
        " if(active)active.abort();\n" +
        " active=null;submit.disabled=false;form.reset();list.replaceChildren();statusLine.textContent='请输入访问码和关键词';\n" +
        "}\n" +
        "byId('clear').onclick=()=>{reset();token.focus()};\n" +
        "addEventListener('pagehide',reset);\n" +
        "form.onsubmit=async e=>{\n" +
        " e.preventDefault();if(active)return;\n" +
        " const request=active=new AbortController();\n" +
        " list.replaceChildren();submit.disabled=true;statusLine.textContent='正在检索…';\n" +
        " try{\n" +
        "  const r=await fetch('/api/v1/search',{method:'POST',headers:{'Content-Type':'text/plain; charset=utf-8','Authorization':'Bearer '+token.value.trim()},body:term.value.trim(),signal:request.signal,credentials:'omit',cache:'no-store',redirect:'error'});\n" +
        "  if(active!==request)return;\n" +
        "  if(!r.ok){statusLine.textContent=messages[r.status]||'请检查共享是否已停止。';return}\n" +
        "  const data=await r.json();if(active!==request)return;\n" +
        "  statusLine.textContent=data.limited?'显示前 '+data.results.length+' 项，请缩小范围':data.results.length?'找到 '+data.results.length+' 项':'没有匹配项，可尝试更短的词组';\n" +
        "  for(const item of data.results){\n" +
        "   const li=document.createElement('li'),name=document.createElement('b'),info=document.createElement('small');\n" +
        "   name.textContent=item.path;info.textContent=item.sizeKiB.toLocaleString()+' KiB'+(item.modified?' · '+new Date(item.modified).toLocaleString():'');\n" +
        "   li.append(name,info);list.append(li);\n" +
        "  }\n" +
        " }catch(err){if(active===request)statusLine.textContent='连接已中断，请确认共享仍开启。'}\n" +
        " finally{if(active===request){active=null;submit.disabled=false}}\n" +
        "};\n";
}
