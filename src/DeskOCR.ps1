# SPDX-License-Identifier: EPL-1.0
param([string]$Source,[string]$Language,[switch]$Boxes,[int]$InputBytes=0,
      [switch]$Session,[switch]$ListLanguages,[switch]$Prepare)
$ErrorActionPreference='Stop'
if (!$Source -and !$Boxes -and !$ListLanguages) {
 [Console]::InputEncoding=[Text.UTF8Encoding]::new($false)
 $Source=[Console]::ReadLine()
}
if (!$Source -and !$Boxes -and !$ListLanguages) { throw 'No input image' }
[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false)
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null=[Windows.Storage.StorageFile,Windows.Storage,ContentType=WindowsRuntime]
$null=[Windows.Storage.Streams.IRandomAccessStream,Windows.Storage.Streams,ContentType=WindowsRuntime]
$null=[Windows.Graphics.Imaging.BitmapDecoder,Windows.Graphics.Imaging,ContentType=WindowsRuntime]
$null=[Windows.Media.Ocr.OcrEngine,Windows.Foundation,ContentType=WindowsRuntime]
$null=[Windows.Globalization.Language,Windows.Globalization,ContentType=WindowsRuntime]

$awaiter=[System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {$_.Name -eq 'AsTask' -and $_.IsGenericMethod -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation' + [char]96 + '1'} | Select-Object -First 1
function Wait-WinOperation($operation,[type]$type){
 $task=$awaiter.MakeGenericMethod($type).Invoke($null,@($operation))
 $task.GetAwaiter().GetResult()
}
if ($ListLanguages -or $Session) {
 $available=@(foreach ($tag in 'zh-Hans-CN','en-US','de-DE') {
  if ([Windows.Media.Ocr.OcrEngine]::IsLanguageSupported([Windows.Globalization.Language]::new($tag))) { $tag }
 })
 if ($ListLanguages) {
  [Console]::WriteLine('LANG '+($available -join ','))
  exit 0
 }
} else {
 $engine=[Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage([Windows.Globalization.Language]::new($Language))
 if(!$engine){exit 21}
}
# Windows OCR sometimes drops a leading character or a line at an extreme
# character size. Re-read only Chinese text, using one decoded bitmap at a time.
function Invoke-FolioOcrPass($decoder,[double]$scale,$region=$null,[string]$filter='Linear',$cells=$null){
 $transform=New-Object Windows.Graphics.Imaging.BitmapTransform
 $transform.ScaledWidth=[Math]::Max(1,[int]($decoder.PixelWidth*$scale))
 $transform.ScaledHeight=[Math]::Max(1,[int]($decoder.PixelHeight*$scale))
 $ox=0; $oy=0
 if ($region) {
  # BitmapTransform.Bounds is in scaled, EXIF-oriented coordinates.
  $pw=[int]($decoder.OrientedPixelWidth*$scale)
  $ph=[int]($decoder.OrientedPixelHeight*$scale)
  $ox=[Math]::Max(0,[int][Math]::Floor($region.X*$scale))
  $oy=[Math]::Max(0,[int][Math]::Floor($region.Y*$scale))
  $w=[Math]::Min($pw,[int][Math]::Ceiling($region.EndX*$scale))-$ox
  $h=[Math]::Min($ph,[int][Math]::Ceiling($region.EndY*$scale))-$oy
  if ($w -lt 8 -or $h -lt 8 -or $w -gt 2300 -or $h -gt 2300 -or [long]$w*$h -gt 1800000) { throw 'Invalid crop' }
  $bounds=New-Object Windows.Graphics.Imaging.BitmapBounds
  $bounds.X=$ox; $bounds.Y=$oy; $bounds.Width=$w; $bounds.Height=$h
  $transform.Bounds=$bounds
  $transform.InterpolationMode=$filter
 }
 if ($cells) {
  # Only an isolated row is probed. Insert hairlines in a private raster.
  # Keep the original frame and coordinates. Never modify the source.
  if (!$region -or $w -gt 1024 -or $h -gt 320) { throw 'Row exceeds probe budget' }
  $provider=Wait-WinOperation ($decoder.GetPixelDataAsync([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8,[Windows.Graphics.Imaging.BitmapAlphaMode]::Premultiplied,$transform,[Windows.Graphics.Imaging.ExifOrientationMode]::RespectExifOrientation,[Windows.Graphics.Imaging.ColorManagementMode]::DoNotColorManage)) ([Windows.Graphics.Imaging.PixelDataProvider])
  $pixels=$provider.DetachPixelData()
  if ($pixels.Length -ne 4*$w*$h) { throw 'Incomplete row' }
  $white=[byte[]]@(255,255,255,255)
  for ($i=1; $i -lt $cells.CountX; $i++) {
   $center=[int](($cells.Left+$i*$cells.Step)*$scale)-$ox
   if ($center -lt 2 -or $center -ge $w-2) { throw 'Invalid column edge' }
   for ($p=4*$center; $p -lt $pixels.Length; $p+=4*$w) { [Array]::Copy($white,0,$pixels,$p,4) }
  }
  $buffer=[System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeBufferExtensions]::AsBuffer([byte[]]$pixels)
  $bitmap=[Windows.Graphics.Imaging.SoftwareBitmap]::new([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8,[int]$w,[int]$h,[Windows.Graphics.Imaging.BitmapAlphaMode]::Premultiplied)
  try { $bitmap.CopyFromBuffer($buffer) } catch { $bitmap.Dispose(); throw }
 } else {
  $bitmap=Wait-WinOperation ($decoder.GetSoftwareBitmapAsync([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8,[Windows.Graphics.Imaging.BitmapAlphaMode]::Premultiplied,$transform,[Windows.Graphics.Imaging.ExifOrientationMode]::RespectExifOrientation,[Windows.Graphics.Imaging.ColorManagementMode]::DoNotColorManage)) ([Windows.Graphics.Imaging.SoftwareBitmap])
 }
 try {
  if (!$region) { $pw=$bitmap.PixelWidth; $ph=$bitmap.PixelHeight }
  $res=Wait-WinOperation ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])
  return [pscustomobject]@{Lines=@($res.Lines); Angle=$res.TextAngle; W=$bitmap.PixelWidth; H=$bitmap.PixelHeight
                           X=$ox; Y=$oy; PageW=$pw; PageH=$ph}
 } finally { $bitmap.Dispose() }
}

# Normalize rectangles to the original page. Coordinates stay in the local
# pipe for preview and multilingual alignment. Search caches hold text only.
function Get-FolioOcrLines($result,[double]$scale){
 $lines=@($result.Lines)
 if ($lines.Count -gt 128 -or [Math]::Abs([double]$result.Angle) -gt 15) { return }
 # Windows reports each pass in its own deskewed frame. Map the centres
 # back around the image centre before comparing rows at different scales.
 $angle=[double]$result.Angle*[Math]::PI/180
 $cos=[Math]::Cos($angle); $sin=[Math]::Sin($angle)
 $total=0
 foreach ($line in $lines) {
  $words=@($line.Words)
  $total += $words.Count
  if ($total -gt 1800 -or $words.Count -eq 0) { return }
  $left=1e9; $top=1e9; $right=0.0; $bottom=0.0
  foreach ($word in $words) {
   $box=$word.BoundingRect
   $left=[Math]::Min($left,[double]$box.X)
   $top=[Math]::Min($top,[double]$box.Y)
   $right=[Math]::Max($right,[double]$box.X+$box.Width)
   $bottom=[Math]::Max($bottom,[double]$box.Y+$box.Height)
  }
  if ($right -le $left -or $bottom -le $top) { return }
  $w=$right-$left; $h=$bottom-$top
  $dx=($left+$right-$result.W)/2; $dy=($top+$bottom-$result.H)/2
  $left=($result.W-$w)/2+$cos*$dx-$sin*$dy+$result.X
  $top=($result.H-$h)/2+$sin*$dx+$cos*$dy+$result.Y
  $right=$left+$w; $bottom=$top+$h
  [pscustomobject]@{
   Raw=$line.Text; Words=$words; Frame=$result
   Key=($line.Text -replace '[ \t]+','')
   Left=$left/$scale; Right=$right/$scale; Top=$top/$scale; Bottom=$bottom/$scale
   Height=$h/$scale; Width=$w/$scale
   Pixels=$h
  }
 }
}

function Test-FolioOcrExtension([string]$old,[string]$new){
 # A missing glyph may be inserted. Never change, reorder or remove old glyphs.
 if ($old -notmatch '^[\u3400-\u4dbf\u4e00-\u9fff]{2,63}$' -or
     $new.Length -ne ($old.Length+1)) { return $false }
 $i=0
 while ($i -lt $old.Length -and $old[$i] -ceq $new[$i]) { $i++ }
 return $new.Remove($i,1) -ceq $old
}

function Get-FolioOcrCandidates($baseRows,$otherRows){
 # Overlapping columns and mixed text are deliberately left as recognized.
 foreach ($line in $otherRows) {
  if ($line.Key -notmatch '^[\u3400-\u4dbf\u4e00-\u9fff]{3,64}$') { continue }
  $aspect=$line.Width/($line.Key.Length*$line.Height)
  if ($aspect -lt 0.6 -or $aspect -gt 1.65) { continue }
  $match=-1; $insert=$baseRows.Count; $above=-1; $blocked=$false; $side=$false
  for ($i=0; $i -lt $baseRows.Count; $i++) {
   $row=$baseRows[$i]
   # Do not let the next column reset the vertical order of the current one.
   $horizontal=[Math]::Min($line.Right,$row.Right)-[Math]::Max($line.Left,$row.Left)
   if ($horizontal -lt -1.5*[Math]::Max($row.Height,$line.Height)) { $side=$true; continue }
   $overlap=[Math]::Min($line.Bottom,$row.Bottom)-[Math]::Max($line.Top,$row.Top)
   if ($overlap -le 0) {
    if ($row.Top -ge $line.Bottom -and $insert -eq $baseRows.Count) { $insert=$i }
    if ($row.Bottom -le $line.Top) {
     if ($insert -ne $baseRows.Count) { $blocked=$true; break }
     $above=$i
    }
    continue
   }
   if ($match -ge 0 -or $overlap -lt 0.55*[Math]::Max($row.Height,$line.Height) -or
       $horizontal -lt 0.75*$row.Width -or !(Test-FolioOcrExtension $row.Key $line.Key)) {
    $blocked=$true; break
   }
   $match=$i
  }
  if ($blocked) { continue }
  if ($match -lt 0) {
   # Only fill an interior gap between consecutive, horizontally aligned
   # neighbours. Keep ambiguous row-major or overlapping columns unchanged.
   if ($side) {
    if ($above -lt 0 -or $insert -ne ($above+1) -or $insert -ge $baseRows.Count) { continue }
    foreach ($index in @($above,$insert)) {
     $near=$baseRows[$index]
     $x=[Math]::Min($line.Right,$near.Right)-[Math]::Max($line.Left,$near.Left)
     if ($x -lt 0.65*[Math]::Min($line.Width,$near.Width)) { $blocked=$true; break }
    }
    if ($blocked) { continue }
   }
   # Word boxes may shift when the OCR engine estimates a different skew.
   # A missing line needs both an increased line count and a stable neighbour.
   if ($otherRows.Count -le $baseRows.Count -or $baseRows.Key -ccontains $line.Key) { continue }
   $anchored=$false
   foreach ($idx in @(($insert-1),$insert)) {
    if ($idx -lt 0 -or $idx -ge $baseRows.Count) { continue }
    $near=$baseRows[$idx]
    foreach ($candidate in $otherRows) {
     if ($candidate.Key -ceq $near.Key -and
         [Math]::Abs($candidate.Top-$near.Top) -le 0.6*$near.Height -and
         [Math]::Abs($candidate.Left-$near.Left) -le 0.3*$near.Width) {
      $anchored=$true; break
     }
    }
    if ($anchored) { break }
   }
   if (!$anchored) { continue }
  }
  if ($match -ge 0) { $insert=-1 }
  [pscustomobject]@{Line=$line; Replace=$match; Insert=$insert; Columns=$side}
 }
}

function Get-FolioOcrRepairs($decoder,$first,[double]$scale,[double]$limit,$timer){
 $rows=@(Get-FolioOcrLines $first $scale)
 if ($rows.Count -ne @($first.Lines).Count -or !$rows.Count) { return }
 $heights=@($rows | Where-Object { $_.Key -match '^[\u3400-\u4dbf\u4e00-\u9fff]{2,64}$' } |
             ForEach-Object { $_.Pixels } | Sort-Object)
 if (!$heights.Count) { return }
 $median=$heights[[int][Math]::Floor($heights.Count/2)]
 if ($median -lt 31) {
  $room=$limit/$scale
  if ($room -lt 1.12) { return }
  $factor=if ($median -lt 22) { 1.5 } else { 1.25 }
  $thirdScale=$scale*[Math]::Min(1.70,$room)
  $secondScale=[Math]::Min($scale*$factor,($scale+0.75*($thirdScale-$scale)))
 } elseif ($median -gt 56) {
  $secondScale=$scale*0.65
  $thirdScale=$scale*0.45
 } elseif ([Math]::Abs([double]$first.Angle) -gt 2.5 -or $heights[0] -lt ($median*0.70)) {
  # Tilt or mixed-size type can hide the first character even at ordinary sizes.
  $secondScale=$scale*0.86
  $thirdScale=if ($limit -gt $scale*1.14) { [Math]::Min($scale*1.20,$limit) } else { $scale*0.72 }
 } else { return }
 if ($timer.ElapsedMilliseconds -gt 2500) { return }
 $second=Invoke-FolioOcrPass $decoder $secondScale
 $more=@(Get-FolioOcrLines $second $secondScale)
 if (!$more.Count -or $more.Count -ne @($second.Lines).Count) { return }
 $candidates=@(Get-FolioOcrCandidates $rows $more)
 if (!$candidates.Count -or $timer.ElapsedMilliseconds -gt 4500) { return }
 # A stronger enlargement can merge two neighbouring columns. When an
 # interior gap was recovered, confirm it with an intermediate enlargement.
 if ($secondScale -gt $scale*1.25 -and @($candidates | Where-Object { $_.Columns -and $_.Insert -ge 0 }).Count) {
  $thirdScale=$scale+0.75*($secondScale-$scale)
 }
 $third=Invoke-FolioOcrPass $decoder $thirdScale
 $check=@(Get-FolioOcrLines $third $thirdScale)
 if (!$check.Count -or $check.Count -ne @($third.Lines).Count) { return }
 $confirmed=@(Get-FolioOcrCandidates $rows $check)
 foreach ($a in $candidates) {
  foreach ($b in $confirmed) {
   if ($a.Replace -ne $b.Replace -or $a.Insert -ne $b.Insert -or $a.Line.Key -cne $b.Line.Key) { continue }
   $x=[Math]::Min($a.Line.Right,$b.Line.Right)-[Math]::Max($a.Line.Left,$b.Line.Left)
   $y=[Math]::Min($a.Line.Bottom,$b.Line.Bottom)-[Math]::Max($a.Line.Top,$b.Line.Top)
   if ($x -ge 0.75*[Math]::Max($a.Line.Width,$b.Line.Width) -and
       $y -ge 0.50*[Math]::Max($a.Line.Height,$b.Line.Height)) {
    $a
    break
   }
  }
 }
}

# Re-read only small, well-separated Chinese columns. Keep one complete
# physical reading (including its original word rectangles), never splice
# glyphs, guess a word from a dictionary, or rewrite numbers and mixed labels.
function Find-FolioAlignedLine($old,$rows){
 $found=$null
 foreach ($row in $rows) {
  $y=[Math]::Min($old.Bottom,$row.Bottom)-[Math]::Max($old.Top,$row.Top)
  $x=[Math]::Min($old.Right,$row.Right)-[Math]::Max($old.Left,$row.Left)
  if ($x -le 0 -or $y -le 0) { continue }
  $minX=0.75*[Math]::Max($old.Width,$row.Width)
  if ($row.Key.Length -eq $old.Key.Length+1) {
   $minX=[Math]::Max(0.66*[Math]::Max($old.Width,$row.Width),0.87*[Math]::Min($old.Width,$row.Width))
  }
  if ($found -or $x -lt $minX -or
      $y -lt 0.56*[Math]::Max($old.Height,$row.Height)) { return }
  $found=$row
 }
 $found
}

# Detect a short, truncated Han label whose wider re-reads both locate the
# same end of the line but contain fewer glyphs than square cells. No text
# is assembled here. Accept a complete line only from matching OCR passes.
function Get-FolioJoinedLabel($decoder,$old,$aa,$bb,$col,$region,$glyph,$scale,$cap,$timer) {
 if ($timer.ElapsedMilliseconds -gt 4000 -or $old.Key -notmatch '^[\u3400-\u4dbf\u4e00-\u9fff]{2,3}$') { return }
 $ref=@()
 foreach ($pass in @($aa,$bb)) {
  $match=@($pass | Where-Object {
   $_.Left -le $old.Left+0.2*$glyph -and $_.Right -ge $old.Right-0.2*$glyph -and
   [Math]::Abs(($_.Top+$_.Bottom)-($old.Top+$old.Bottom)) -lt 0.6*$glyph
  })
  if ($match.Count -ne 1 -or $match[0].Key -notmatch '^[\u3400-\u4dbf\u4e00-\u9fff]{3,5}$' -or
      !$match[0].Key.EndsWith($old.Key,[StringComparison]::Ordinal) -or $match[0].Key.Length -ne $old.Key.Length+1 -or
      $match[0].Width -lt 1.4*$old.Width) { return }
  $ref+=$match[0]
 }
 $r=$ref[0]
 if ($r.Key -cne $ref[1].Key -or [Math]::Abs($r.Left-$ref[1].Left) -gt 0.2*$glyph -or
     [Math]::Abs($r.Right-$ref[1].Right) -gt 0.2*$glyph) { return }
 $n=$r.Key.Length+1
 $step=($r.Width+$ref[1].Width)/(2*$n)
 if ($step -lt 0.90*$glyph -or $step -gt 1.12*$glyph) { return }
 $cells=[pscustomobject]@{Left=($r.Left+$ref[1].Left)/2; Step=$step; CountX=$n}
 $line=[pscustomobject]@{X=$region.X; EndX=$region.EndX
        Y=[Math]::Max($region.Y,$old.Top-1.25*$glyph)
        EndY=[Math]::Min($region.EndY,$old.Bottom+1.25*$glyph)}
 foreach ($near in $col) {
  if (![object]::ReferenceEquals($near,$old) -and $near.Top -lt $line.EndY -and $near.Bottom -gt $line.Y) { return }
 }
 $accepted=$null
 foreach ($factor in @(1.0,1.35,1.75)) {
  $t=$scale*$factor
  if ($timer.ElapsedMilliseconds -gt 5000 -or $t -gt $cap -or
      ($line.EndX-$line.X)*$t -gt 1022 -or ($line.EndY-$line.Y)*$t -gt 318) { return }
  try { $raw=Invoke-FolioOcrPass $decoder $t $line 'Linear' $cells } catch { return }
  $read=@(Get-FolioOcrLines $raw $t)
  if ($read.Count -ne 1) { return }
  $word=$read[0]
  if ($word.Key.Length -ne $n -or $word.Key -notmatch '^[\u3400-\u4dbf\u4e00-\u9fff]+$' -or
      $word.Key[0] -cne $r.Key[0] -or $word.Key[$n-1] -cne $r.Key[$r.Key.Length-1] -or
      [Math]::Abs($word.Left-$r.Left) -gt 0.25*$glyph -or [Math]::Abs($word.Right-$r.Right) -gt 0.25*$glyph -or
      [Math]::Abs($word.Top-$r.Top) -gt 0.35*$glyph -or ($accepted -and $accepted.Key -cne $word.Key)) { return }
  $accepted=$word
 }
 $accepted
}

function Get-FolioColumnRepairs($decoder,$first,[double]$scale,$timer) {
 if ($timer.ElapsedMilliseconds -gt 3300 -or @($first.Lines).Count -lt 4 -or @($first.Lines).Count -gt 64) { return }
 $rows=@(Get-FolioOcrLines $first $scale)
 if ($rows.Count -ne @($first.Lines).Count) { return }
 $plain='^[\u3400-\u4dbf\u4e00-\u9fff]{3,32}$'
 $sizes=@($rows | Where-Object { $_.Key -match $plain } | ForEach-Object { $_.Pixels } | Sort-Object)
 if ($sizes.Count -lt 4) { return }
 $median=$sizes[[int][Math]::Floor($sizes.Count/2)]
 if ($median -lt 10 -or $median -gt 26) { return }
 $glyph=$median/$scale
 $ordered=@($rows | Sort-Object Left)
 $gap=0; $edge=$ordered[0].Right
 foreach ($row in $ordered) {
  if ($row.Left-$edge -gt $gap) { $gap=$row.Left-$edge; $split=($row.Left+$edge)/2 }
  $edge=[Math]::Max($edge,$row.Right)
 }
 if ($gap -lt [Math]::Max(4*$glyph,0.10*$first.W/$scale)) { return }
 $groups=@{}
 $groups[0]=@($rows | Where-Object { $_.Right -lt $split })
 $groups[1]=@($rows | Where-Object { $_.Left -gt $split })
 if ($groups[0].Count+$groups[1].Count -ne $rows.Count) { return }
 $regions=@()
 foreach ($side in @(0,1)) {
  $col=$groups[$side]
  if (@($col | Where-Object { $_.Key -match $plain -and $_.Pixels -le 28 }).Count -lt 2) { return }
  $left=($col | Measure-Object Left -Minimum).Minimum
  $right=($col | Measure-Object Right -Maximum).Maximum
  $top=($col | Measure-Object Top -Minimum).Minimum
  $bottom=($col | Measure-Object Bottom -Maximum).Maximum
  if ($bottom-$top -lt 2.4*$glyph) { return }
  $pad=[Math]::Min(4*$glyph,$gap*0.42)
  # Align the margins outwards so a one-pixel change in the initial boxes
  # does not move the entire column into a different sampling grid.
  $x0=16*[Math]::Floor(($left-$pad)/16); $x1=16*[Math]::Ceiling(($right+$pad)/16)
  $y0=16*[Math]::Floor(($top-3.5*$glyph)/16); $y1=16*[Math]::Ceiling(($bottom+3.5*$glyph)/16)
  if ($side -eq 0) { $x1=[Math]::Min($x1,$split) } else { $x0=[Math]::Max($x0,$split) }
  $regions+=[pscustomobject]@{X=[Math]::Max(0.0,$x0); Y=[Math]::Max(0.0,$y0)
        EndX=[Math]::Min($first.W/$scale,$x1); EndY=[Math]::Min($first.H/$scale,$y1)}
 }
 if ([Math]::Min($regions[0].EndY,$regions[1].EndY)-[Math]::Max($regions[0].Y,$regions[1].Y) -lt 3*$glyph) { return }
 foreach ($side in @(0,1)) {
  if ($timer.ElapsedMilliseconds -gt 4500) { return }
  $region=$regions[$side]
  $w=$region.EndX-$region.X; $h=$region.EndY-$region.Y
  $cap=[Math]::Min(2296/[Math]::Max($w,$h),[Math]::Sqrt(1780000/($w*$h)))
  $cap=[Math]::Min($cap,4600.0/[Math]::Max($decoder.PixelWidth,$decoder.PixelHeight))
  $high=[Math]::Min($cap,$scale*[Math]::Min(2.0,42/$median))
  $low=$high*0.80
  if ($low -lt 1.24*$scale) { continue }
  $a=Invoke-FolioOcrPass $decoder $low $region
  $aa=@(Get-FolioOcrLines $a $low)
  if (!$aa.Count -or $aa.Count -ne @($a.Lines).Count -or $timer.ElapsedMilliseconds -gt 5000) { continue }
  $b=Invoke-FolioOcrPass $decoder $high $region
  $bb=@(Get-FolioOcrLines $b $high)
  if (!$bb.Count -or $bb.Count -ne @($b.Lines).Count) { continue }
  $col=$groups[$side]
  if (($aa.Key -join ' ') -ceq ($col.Key -join ' ') -and ($bb.Key -join ' ') -ceq ($col.Key -join ' ')) { continue }
  if ($timer.ElapsedMilliseconds -gt 5000) { continue }
  $sparse=$groups[0].Count -le 4 -and $groups[1].Count -le 4
  # The largest samples can share interpolation artefacts. Vary the pixel
  # grid for skewed lines and for sparse pages with very few text anchors.
  $extra=$high*0.95
  if ($sparse -or [Math]::Abs([double]$first.Angle) -gt 1.5) {
   $extra=[Math]::Min($scale*1.35,$low*0.925)
  }
  $c=Invoke-FolioOcrPass $decoder $extra $region
  $cc=@(Get-FolioOcrLines $c $extra)
  if (!$cc.Count -or $cc.Count -ne @($c.Lines).Count) { continue }
  $dd=@()
  if ($sparse -and $timer.ElapsedMilliseconds -lt 5000) {
   $fourth=$high*0.875
   $d=Invoke-FolioOcrPass $decoder $fourth $region 'Cubic'
   $dd=@(Get-FolioOcrLines $d $fourth)
   if ($dd.Count -ne @($d.Lines).Count) { $dd=@() }
  }
  for ($i=0; $i -lt $rows.Count; $i++) {
   $old=$rows[$i]
   if ($old.Left -lt $region.X -or $old.Right -gt $region.EndX -or $old.Pixels -gt 28) { continue }
   if ($sparse -and $old.Key.Length -le 3) {
    $recovered=Get-FolioJoinedLabel $decoder $old $aa $bb $col $region $glyph $scale $cap $timer
    if ($recovered) {
     [pscustomobject]@{Replace=$i; Insert=-1; Line=$recovered}
     continue
    }
   }
   if ($old.Key -notmatch $plain) { continue }
   # A single glyph split into radicals is not reliable substitution evidence.
   $aspect=$old.Width/($old.Key.Length*$old.Height)
   if ($aspect -lt 0.86 -or $aspect -gt 1.28) { continue }
   # Each pass votes once for an entire line with the same physical
   # coordinates. Never take individual characters from different passes.
   $votes=@{}
   $one=$null
   foreach ($pass in @($aa,$bb,$cc,$dd)) {
    $candidate=Find-FolioAlignedLine $old $pass
    if (!$candidate -or $candidate.Key -ceq $old.Key -or $candidate.Key -notmatch $plain) { continue }
    $votes[$candidate.Key]++
    if ($votes[$candidate.Key] -eq 3) { $one=$candidate; break }
   }
   if (!$one) { continue }
   # Do not introduce isolated side forms of Chinese radicals. They often
   # mean that the enlarged pass split one character into two.
   if ($one.Key -match '[\u4ebb\u5202\u5196\u51ab\u5f73\u5fc4\u624c\u6535\u6c35\u706c\u72ad\u793b\u8864\u7e9f\u8ba0\u8fb6\u9485\u961d]') { continue }
   if ($one.Key.Length -eq $old.Key.Length) {
    $different=0
    for ($j=0; $j -lt $old.Key.Length; $j++) { if ($old.Key[$j] -cne $one.Key[$j]) { $different++ } }
    if ($different -gt 2 -or $different*2 -gt $old.Key.Length) { continue }
    # Avoid replacing a complete two-glyph prefix/suffix on a short label.
    # A skewed, resampled column can reproduce the same false ending.
    if ($different -eq 2 -and ($old.Key.Substring(2) -ceq $one.Key.Substring(2) -or
        $old.Key.Substring(0,$old.Key.Length-2) -ceq $one.Key.Substring(0,$one.Key.Length-2))) { continue }
   } elseif ($one.Key.Length -eq $old.Key.Length+1) {
    if (!(Test-FolioOcrExtension $old.Key $one.Key)) {
     # An extra end glyph and one changed glyph require three independent
     # readings, two adjacent preserved characters and a matching page edge.
     $anchored=$false
     foreach ($offset in @(0,1)) {
      $edgeDelta=if ($offset) { $one.Right-$old.Right } else { $one.Left-$old.Left }
      if ([Math]::Abs($edgeDelta) -gt 0.35*$old.Height) { continue }
      $different=0; $run=0; $adjacent=$false
      for ($j=0; $j -lt $old.Key.Length; $j++) {
       if ($old.Key[$j] -cne $one.Key[$j+$offset]) { $different++; $run=0 }
       else { $run++; if ($run -ge 2) { $adjacent=$true } }
      }
      if ($different -eq 1 -and $adjacent) { $anchored=$true; break }
     }
     if (!$anchored) { continue }
    }
   } else { continue }
   [pscustomobject]@{Replace=$i; Insert=-1; Line=$one}
  }
  if ($bb.Count -le $col.Count) { continue }
  $gaps=@(Get-FolioOcrCandidates $col $bb | Where-Object { $_.Insert -gt 0 -and $_.Insert -lt $col.Count })
  if (!$gaps.Count) { continue }
  $verified=@(Get-FolioOcrCandidates $col $cc)
  foreach ($fix in $gaps) {
   # Only a single unambiguous gap between two physical neighbours in
   # the original reading order may be filled. Never mix columns.
   $slot=$fix.Insert
   $prior=$col[$slot-1]; $next=$col[$slot]
   $pos=[array]::IndexOf($rows,$next)
   if ($pos -lt 1 -or ![object]::ReferenceEquals($rows[$pos-1],$prior)) { continue }
   $line=$fix.Line
   if ($prior.Bottom -gt $line.Top -or $next.Top -lt $line.Bottom -or
       $line.Height -lt 0.70*$glyph -or $line.Height -gt 1.35*$glyph -or
       [Math]::Abs($line.Left-$prior.Left) -gt $glyph -or [Math]::Abs($line.Left-$next.Left) -gt $glyph) { continue }
   $same=@($verified | Where-Object { $_.Insert -eq $slot })
   if ($same.Count -ne 1 -or $same[0].Line.Key -cne $line.Key -or
       @($gaps | Where-Object { $_.Insert -eq $slot }).Count -ne 1) { continue }
   $third=Find-FolioAlignedLine $line $cc
   if ($third -and $third.Key -ceq $line.Key) { [pscustomobject]@{Replace=-1; Insert=$pos; Line=$line} }
  }
 }
}

# An empty first pass can hide an entire small label. Accept only independent
# readings with identical text, order, locations and plausible line geometry.
function Get-FolioBlankRetry($decoder,[double]$scale,[double]$limit,$timer) {
 if ($timer.ElapsedMilliseconds -gt 1800) { return }
 $up=$limit/$scale
 if ($up -ge 1.30) {
  $b=$scale*[Math]::Min(1.30,1+($up-1)*0.55)
  $c=$scale*[Math]::Min(1.70,$up)
 } else { $b=$scale*0.75; $c=$scale*0.60 }
 $second=Invoke-FolioOcrPass $decoder $b
 $rows=@(Get-FolioOcrLines $second $b)
 if (!$rows.Count -or $rows.Count -gt 8 -or $rows.Count -ne @($second.Lines).Count -or $timer.ElapsedMilliseconds -gt 4000) { return }
 $third=Invoke-FolioOcrPass $decoder $c
 $check=@(Get-FolioOcrLines $third $c)
 if ($check.Count -ne $rows.Count -or $check.Count -ne @($third.Lines).Count) { return }
 for ($i=0; $i -lt $rows.Count; $i++) {
  $one=$rows[$i]; $two=$check[$i]
  if ($one.Key -cne $two.Key -or $one.Key -notmatch '^[\u3400-\u4dbf\u4e00-\u9fff]{3,48}$') { return }
  if ($i -gt 0 -and $rows[$i-1].Bottom -gt $one.Top) { return }
  $ratio=$one.Width/($one.Key.Length*$one.Height)
  $x=[Math]::Min($one.Right,$two.Right)-[Math]::Max($one.Left,$two.Left)
  $y=[Math]::Min($one.Bottom,$two.Bottom)-[Math]::Max($one.Top,$two.Top)
  if ($ratio -lt 0.6 -or $ratio -gt 1.65 -or $x -lt 0.78*[Math]::Max($one.Width,$two.Width) -or
      $y -lt 0.55*[Math]::Max($one.Height,$two.Height)) { return }
 }
 $second
}

# Coordinates are relative to the actual raster provided by the preview.
# Undo the OCR engine's text angle and cover the rotated word's four corners.
function Write-FolioWordBoxes($words,$frame,[int]$index) {
 $angle=[double]$frame.Angle*[Math]::PI/180
 $cos=[Math]::Cos($angle); $sin=[Math]::Sin($angle)
 foreach ($word in $words) {
  if (!$word.Text) { continue }
  $box=$word.BoundingRect
  $dx=$box.X+0.5*($box.Width-$frame.W); $dy=$box.Y+0.5*($box.Height-$frame.H)
  $cx=$frame.W/2+$cos*$dx-$sin*$dy; $cy=$frame.H/2+$sin*$dx+$cos*$dy
  $halfW=0.5*([Math]::Abs($cos)*$box.Width+[Math]::Abs($sin)*$box.Height)
  $halfH=0.5*([Math]::Abs($sin)*$box.Width+[Math]::Abs($cos)*$box.Height)
  $cx+=$frame.X; $cy+=$frame.Y
  $pw=$frame.PageW; $ph=$frame.PageH
  if ($warp) {
   # Undo the fitted rotation after Windows' own text angle and crop.
   # Use the actual frame size for repairs at a different sampling scale.
   $sx=$warp.OutW/$pw; $sy=$warp.OutH/$ph
   $dx=($cx-$pw/2)*$sx; $dy=($cy-$ph/2)*$sy
   $pw=$warp.W; $ph=$warp.H
   $cx=$pw/2+$warp.Cos*$dx-$warp.Sin*$dy
   $cy=$ph/2+$warp.Sin*$dx+$warp.Cos*$dy
   $a=$halfW*$sx; $b=$halfH*$sy
   $halfW=$warp.Cos*$a+[Math]::Abs($warp.Sin)*$b
   $halfH=[Math]::Abs($warp.Sin)*$a+$warp.Cos*$b
   if ($cx+$halfW -le 0 -or $cx-$halfW -ge $pw -or $cy+$halfH -le 0 -or $cy-$halfH -ge $ph) { continue }
  }
  $x0=[int](100000*($cx-$halfW)/$pw); $x1=[int](100000*($cx+$halfW)/$pw)
  $y0=[int](100000*($cy-$halfH)/$ph); $y1=[int](100000*($cy+$halfH)/$ph)
  $encoded=[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes([string]$word.Text))
  [Console]::WriteLine("$index $x0 $y0 $x1 $y1 $encoded")
 }
}

$splitRadicals='[\u4ebb\u8ba0\u6c35\u7e9f\u624c\u5202\u9485\u793b\u5fc4\u8864\u9963\u51ab\u72ad]'
# A short Chinese label can break into radicals or lose glyphs just before a
# Latin field. Only inspect the damaged prefix, never the number/amount after
# it. The two agreeing reads must cover the old span at different scales.
function Get-FolioMixedLabel($decoder,$row,[double]$scale,$timer,[int]$until) {
 $words=$row.Words
 if ($words.Count -lt 4 -or $words.Count -gt 100 -or
     [Math]::Abs([double]$row.Frame.Angle) -gt 0.3 -or $row.Pixels -lt 18 -or $row.Pixels -gt 78) { return }
 $lead=0; $old=''; $gap=0.0; $end=0.0
 while ($lead -lt $words.Count -and $lead -le 12) {
  $word=$words[$lead]
  if ($word.Text -match '^[A-Za-z]{2}') { break }
  if ($word.Text -notmatch '^[\u3400-\u4dbf\u4e00-\u9fff/]+$') { return }
  if ($lead) { $gap=[Math]::Max($gap,$word.BoundingRect.X-$end) }
  $old+=$word.Text
  $end=[double]$word.BoundingRect.X+$word.BoundingRect.Width
  $lead++
 }
 if ($lead -lt 3 -or $lead -gt 12 -or $lead -ge $words.Count -or $old.Length -gt 12) { return }
 $broken=$old -match $splitRadicals
 $skipped=$gap -gt 1.15*$row.Pixels -and $old -match '^[\u3400-\u9fff]+/[\u3400-\u9fff]+$'
 if (!$broken -and !$skipped) { return }
 $x=[double]$words[0].BoundingRect.X
 $next=[double]$words[$lead].BoundingRect.X
 if ($next -le $end -or $next-$end -gt 1.3*$row.Pixels -or $end-$x -gt 650) { return }
 $margin=[Math]::Min(15.0/$scale,$row.Height*0.35)
 $region=[pscustomobject]@{X=[Math]::Max(0.0,$row.Left-$margin);Y=[Math]::Max(0.0,$row.Top-$margin)
      EndX=($end+$next)/(2*$scale);EndY=$row.Bottom+$margin}
 $seen=@{}
 foreach ($factor in 0.68,0.84,1.50) {
  if ($timer.ElapsedMilliseconds -gt $until) { return }
  $probe=Invoke-FolioOcrPass $decoder ($scale*$factor) $region 'Cubic'
  $lines=@(Get-FolioOcrLines $probe ($scale*$factor))
  if ($lines.Count -ne 1 -or @($probe.Lines).Count -ne 1) { continue }
  $candidate=$lines[0]; $key=$candidate.Key
  if ($key -notmatch '^[\u3400-\u4dbf\u4e00-\u9fff]{2,14}$' -or
      [Math]::Abs($candidate.Left-$row.Left) -gt $row.Height*0.30 -or
      [Math]::Abs($candidate.Right-$end/$scale) -gt $row.Height*0.30 -or
      [Math]::Abs($candidate.Top-$row.Top) -gt $row.Height*0.35 -or
      [Math]::Abs($candidate.Bottom-$row.Bottom) -gt $row.Height*0.35) { continue }
  if ($broken) {
   # Exactly one split character rejoins. All other characters must agree.
   if ($key.Length -ne $old.Length-1) { continue }
   $j=0
   while ($j -lt $key.Length -and $key[$j] -ceq $old[$j]) { $j++ }
   if ($j -ge $key.Length -or $old.Substring($j,2) -notmatch $splitRadicals -or
       $key -match $splitRadicals -or $old.Substring($j+2) -cne $key.Substring($j+1)) { continue }
  } elseif ($key.Length -le $old.Length -or $key.Length -gt $old.Length+3 -or
            $key[0] -cne $old[0] -or $key[-1] -cne $old[-1]) { continue }
  if ($seen.ContainsKey($key)) { return [pscustomobject]@{Row=$candidate;Skip=$lead} }
  $seen[$key]=$true
 }
}

function Read-FolioLanguage($decoder){
 $max=[Math]::Min(2300,[int][Windows.Media.Ocr.OcrEngine]::MaxImageDimension)

 $limit=$max/[Math]::Max($decoder.PixelWidth,$decoder.PixelHeight)
 $scale=[Math]::Min(1.0,$limit)
 $timer=[Diagnostics.Stopwatch]::StartNew()
 $first=Invoke-FolioOcrPass $decoder $scale
 if ($Language -like 'zh-*' -and @($first.Lines).Count -eq 0) {
  try {
   $retry=Get-FolioBlankRetry $decoder $scale $limit $timer
   if ($retry) { $first=$retry }
  } catch { }
 }
 $original=@(foreach($line in $first.Lines){$line.Text})
 $layout=@(for ($n=0; $n -lt $first.Lines.Count; $n++) {
  $line=$first.Lines[$n]
  [pscustomobject]@{Raw=$line.Text; Words=@($line.Words); Frame=$first; BaseIndex=$n}
 })
 $outputLines=$original
 if ($Language -like 'zh-*' -and $original.Count -gt 0 -and !$retry) {
  try {
   $repairs=@(Get-FolioOcrRepairs $decoder $first $scale $limit $timer)
   try {
    $columns=@(Get-FolioColumnRepairs $decoder $first $scale $timer)
    foreach ($fix in $columns) {
     # An array's Insert member is a method. Compare each candidate's
     # numeric slot explicitly and keep the original full-page consensus.
     $used=$false
     foreach ($other in $repairs) {
      if (($fix.Replace -ge 0 -and $other.Replace -eq $fix.Replace) -or
          ($fix.Insert -ge 0 -and $other.Insert -eq $fix.Insert)) { $used=$true; break }
     }
     if (!$used) { $repairs+=$fix }
    }
   } catch { }
   if ($repairs.Count) {
    $replace=@{}; $insert=@{}
    foreach ($fix in $repairs) {
     if ($fix.Replace -ge 0) {
      if ($replace.ContainsKey($fix.Replace)) { throw 'Ambiguous line' }
      $replace[$fix.Replace]=$fix.Line
     } else {
      if ($insert.ContainsKey($fix.Insert)) { throw 'Ambiguous insertion' }
      $insert[$fix.Insert]=$fix.Line
     }
    }
    $updated=@(for ($i=0; $i -le $original.Count; $i++) {
     if ($insert.ContainsKey($i)) { $insert[$i] }
     if ($i -lt $original.Count) {
      if ($replace.ContainsKey($i)) { $replace[$i] } else { $layout[$i] }
     }
    })
    $outputLines=@(foreach ($line in $updated){$line.Raw})
    $layout=$updated
   }
  } catch {
   # Optional passes must never replace good primary text with an error.
   $outputLines=$original
  }
 }
 if ($Boxes -or $Session) {
  $count=0
  $checks=0
  $baseRows=$null
  # Allow up to four bounded label checks to finish on a busy machine.
  # Only suspect mixed labels pay this cost. The page deadline still applies.
  $until=[Math]::Min(9000,[int]$timer.ElapsedMilliseconds+2600)
  for ($i=0; $i -lt $layout.Count; $i++) {
   $words=$layout[$i].Words
   $fix=$null
   if ($Session -and $Language -eq 'zh-Hans-CN' -and !$retry -and
       $layout.Count -le 64 -and $checks -lt 4 -and $timer.ElapsedMilliseconds -lt $until -and
       [object]::ReferenceEquals($layout[$i].Frame,$first) -and
       ($layout[$i].Raw -match $splitRadicals -or $layout[$i].Raw.Contains('/'))) {
    $checks++
    try {
     if ($null -eq $baseRows) { $baseRows=@(Get-FolioOcrLines $first $scale) }
     if ($baseRows.Count -eq $first.Lines.Count -and $null -ne $layout[$i].BaseIndex) {
      $row=$baseRows[$layout[$i].BaseIndex]
      if ($row.Raw -ceq $layout[$i].Raw) { $fix=Get-FolioMixedLabel $decoder $row $scale $timer $until }
     }
    } catch { $fix=$null }
   }
   if ($fix) {
    $count+=$fix.Row.Words.Count
    Write-FolioWordBoxes $fix.Row.Words $fix.Row.Frame $i
    $words=$words[$fix.Skip..($words.Count-1)]
   }
   $count+=$words.Count
   if ($count -gt 5000) { exit 23 }
   Write-FolioWordBoxes $words $layout[$i].Frame $i
  }
  return
 }
 foreach ($text in $outputLines) { [Console]::WriteLine($text) }
}

function Read-FolioImage($decoder) {
 if (!$Session) { Read-FolioLanguage $decoder; return }
 # A single page, decoder and PowerShell process. The caller only requests
 # another language after inspecting the previous result. EOF cancels work.
 [Console]::WriteLine('LANG '+($available -join ','))
 $done=@()
 while ($done.Count -lt 3) {
  $Language=[Console]::ReadLine()
  if (!$Language) { return }
  if ($available -cnotcontains $Language -or $done -ccontains $Language) { exit 21 }
  $done+=$Language
  $engine=[Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage([Windows.Globalization.Language]::new($Language))
  if (!$engine) { exit 21 }
  try { Read-FolioLanguage $decoder } finally { $engine=$null }
  [Console]::WriteLine('END')
 }
}

# Sample only the current page. No full-size image or filename goes back to
# Java. WIC applies the same EXIF orientation as in the actual language pass.
function Get-FolioPixels($decoder,[double]$scale,[bool]$gray) {
 $transform=New-Object Windows.Graphics.Imaging.BitmapTransform
 $transform.ScaledWidth=[Math]::Max(1,[int]($decoder.PixelWidth*$scale))
 $transform.ScaledHeight=[Math]::Max(1,[int]($decoder.PixelHeight*$scale))
 # Area averaging can turn a black hairline into a pale stroke. Sample
 # actual ink for the quality decision, keep area filtering for reduction.
 if ($gray) { $transform.InterpolationMode='NearestNeighbor' }
 else { $transform.InterpolationMode='Fant' }
 $w=[Math]::Max(1,[int]($decoder.OrientedPixelWidth*$scale))
 $h=[Math]::Max(1,[int]($decoder.OrientedPixelHeight*$scale))
 $format=[Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8
 $alpha=[Windows.Graphics.Imaging.BitmapAlphaMode]::Premultiplied
 # Some WIC codecs reject Gray8 in GetPixelDataAsync. Convert the small
 # oriented sample instead, and send only one byte per pixel to the parent.
 if ($gray) {
  $bitmap=Wait-WinOperation ($decoder.GetSoftwareBitmapAsync($format,$alpha,$transform,[Windows.Graphics.Imaging.ExifOrientationMode]::RespectExifOrientation,[Windows.Graphics.Imaging.ColorManagementMode]::DoNotColorManage)) ([Windows.Graphics.Imaging.SoftwareBitmap])
  try {
   $luma=[Windows.Graphics.Imaging.SoftwareBitmap]::Convert($bitmap,[Windows.Graphics.Imaging.BitmapPixelFormat]::Gray8)
   try {
    if ($luma.PixelWidth -ne $w -or $luma.PixelHeight -ne $h -or $w -gt 384 -or $h -gt 384) { throw 'Invalid sample' }
    $pixels=[byte[]]::new($w*$h)
    $target=[System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeBufferExtensions]::AsBuffer($pixels)
    $luma.CopyToBuffer($target)
    return "GRAY $w $h "+[Convert]::ToBase64String($pixels)
   } finally { $luma.Dispose() }
  } finally { $bitmap.Dispose() }
 }
 $provider=Wait-WinOperation ($decoder.GetPixelDataAsync($format,$alpha,$transform,[Windows.Graphics.Imaging.ExifOrientationMode]::RespectExifOrientation,[Windows.Graphics.Imaging.ColorManagementMode]::DoNotColorManage)) ([Windows.Graphics.Imaging.PixelDataProvider])
 $pixels=$provider.DetachPixelData()
 if ($pixels.Length -ne 4*$w*$h -or $w*$h -gt 3000000) { throw 'Invalid raster' }
 [pscustomobject]@{W=$w; H=$h; Bytes=$pixels}
}

# Apply one bounded correction shared by all language passes. Keep a white
# margin for the rotated corners and dispose the drawing surfaces before OCR.
function Convert-FolioRaster($decoder,$buffer,[int]$tenths,[int]$black,[int]$white) {
 if ([Math]::Abs($tenths) -gt 100 -or $black -lt 0 -or $white -gt 255 -or $white-$black -lt 9) { throw 'Invalid correction' }
 Add-Type -AssemblyName System.Drawing
 $angle=$tenths/10.0; $radians=$angle*[Math]::PI/180
 $cos=[Math]::Cos($radians); $sin=[Math]::Sin($radians)
 $ow=$decoder.OrientedPixelWidth*$cos+$decoder.OrientedPixelHeight*[Math]::Abs($sin)
 $oh=$decoder.OrientedPixelHeight*$cos+$decoder.OrientedPixelWidth*[Math]::Abs($sin)
 $scale=[Math]::Min(1.0,[Math]::Min(2044.0/[Math]::Max($ow,$oh),[Math]::Sqrt(2980000.0/($ow*$oh))))
 $sourcePixels=Get-FolioPixels $decoder $scale $false
 $w=$sourcePixels.W; $h=$sourcePixels.H
 $outW=[int][Math]::Ceiling($w*$cos+$h*[Math]::Abs($sin))
 $outH=[int][Math]::Ceiling($h*$cos+$w*[Math]::Abs($sin))
 if ($outW*$outH -gt 3000000) { throw 'Correction too large' }
 $pin=[Runtime.InteropServices.GCHandle]::Alloc($sourcePixels.Bytes,[Runtime.InteropServices.GCHandleType]::Pinned)
 $inputImage=$outputImage=$graphics=$attrs=$null
 try {
  $inputImage=[Drawing.Bitmap]::new($w,$h,4*$w,[Drawing.Imaging.PixelFormat]::Format32bppPArgb,$pin.AddrOfPinnedObject())
  $outputImage=[Drawing.Bitmap]::new($outW,$outH,[Drawing.Imaging.PixelFormat]::Format24bppRgb)
  $graphics=[Drawing.Graphics]::FromImage($outputImage)
  $graphics.Clear([Drawing.Color]::White)
  $graphics.InterpolationMode='HighQualityBilinear'
  $graphics.TranslateTransform($outW/2.0,$outH/2.0)
  $graphics.RotateTransform(-$angle)
  $graphics.TranslateTransform(-$w/2.0,-$h/2.0)
  $attrs=[Drawing.Imaging.ImageAttributes]::new()
  $matrix=[Drawing.Imaging.ColorMatrix]::new()
  $gain=[Math]::Min(14.0,255.0/($white-$black))
  $shift=1.0-$white*$gain/255.0
  $matrix.Matrix00=$gain; $matrix.Matrix11=$gain; $matrix.Matrix22=$gain
  $matrix.Matrix40=$shift; $matrix.Matrix41=$shift; $matrix.Matrix42=$shift
  $attrs.SetColorMatrix($matrix)
  $graphics.DrawImage($inputImage,[Drawing.Rectangle]::new(0,0,$w,$h),0,0,$w,$h,[Drawing.GraphicsUnit]::Pixel,$attrs)
  $buffer.Capacity=64+(3*$outW+3)*$outH
  $outputImage.Save($buffer,[Drawing.Imaging.ImageFormat]::Bmp)
  $buffer.Position=0
  [pscustomobject]@{W=$w; H=$h; OutW=$outW; OutH=$outH; Cos=$cos; Sin=$sin}
 } finally {
  foreach ($resource in @($attrs,$graphics,$inputImage,$outputImage)) { if ($resource) { $resource.Dispose() } }
  $pin.Free()
 }
}

function Read-LocalImage($stream) {
 $decoder=Wait-WinOperation ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
 if (!$decoder.PixelWidth -or !$decoder.PixelHeight -or [long]$decoder.PixelWidth * $decoder.PixelHeight -gt 80000000) { exit 22 }
 $warp=$null
 if (!$Prepare) { Read-FolioImage $decoder; return }
 try {
  $scale=[Math]::Min(1.0,384.0/[Math]::Max($decoder.PixelWidth,$decoder.PixelHeight))
  $probe=Get-FolioPixels $decoder $scale $true
 } catch { $probe='NONE' }
 [Console]::WriteLine($probe)
 $decision=[Console]::ReadLine()
 if (!$decision) { return }
 if ($decision -notmatch '^FIX (-?[0-9]{1,3}) ([0-9]{1,3}) ([0-9]{1,3})$') { Read-FolioImage $decoder; return }
 $adjusted=$null
 $memory=[IO.MemoryStream]::new()
 try {
  try {
   $warp=Convert-FolioRaster $decoder $memory $Matches[1] $Matches[2] $Matches[3]
   $adjusted=[System.IO.WindowsRuntimeStreamExtensions]::AsRandomAccessStream($memory)
   $decoder=Wait-WinOperation ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($adjusted)) ([Windows.Graphics.Imaging.BitmapDecoder])
  } catch { $warp=$null }
  if ($warp) { [Console]::WriteLine('ADJUSTED') } else { [Console]::WriteLine('ORIGINAL') }
  if ([Console]::ReadLine() -cne 'READ') { return }
  Read-FolioImage $decoder
 } finally {
  if ($adjusted) { $adjusted.Dispose() }
  $memory.Dispose()
 }
}

if ($Boxes) {
 # Keep the selected page in memory. Paths, recognized content and word
 # coordinates are not written to a file or passed as command-line arguments.
 if ($InputBytes -lt 0 -or $InputBytes -gt 16MB -or ($Session -and !$InputBytes)) { exit 22 }
 $memory=[System.IO.MemoryStream]::new($InputBytes)
 try {
  $inputStream=[Console]::OpenStandardInput()
  $buffer=New-Object byte[] 32768
  while ($true) {
   $want=$buffer.Length
   if ($Session -or $InputBytes) {
    $want=[Math]::Min($want,[int]($InputBytes-$memory.Length))
    if (!$want) { break }
   }
   $n=$inputStream.Read($buffer,0,$want)
   if (!$n) { break }
   if ($memory.Length+$n -gt 16MB -or ($InputBytes -and $memory.Length+$n -gt $InputBytes)) { exit 22 }
   $memory.Write($buffer,0,$n)
  }
  if ($InputBytes -and $memory.Length -ne $InputBytes) { exit 22 }
  $memory.Position=0
  $stream=[System.IO.WindowsRuntimeStreamExtensions]::AsRandomAccessStream($memory)
  try { Read-LocalImage $stream } finally { $stream.Dispose() }
 } finally { $memory.Dispose() }
 exit 0
}
$file=Wait-WinOperation ([Windows.Storage.StorageFile]::GetFileFromPathAsync($Source)) ([Windows.Storage.StorageFile])
$stream=Wait-WinOperation ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
 try{Read-LocalImage $stream}finally{$stream.Dispose()}
exit 0
