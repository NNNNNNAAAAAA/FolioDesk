# SPDX-License-Identifier: EPL-1.0
param([string]$Source,[string]$Language,[switch]$Boxes)
$ErrorActionPreference='Stop'
if (!$Source -and !$Boxes) {
 [Console]::InputEncoding=[Text.UTF8Encoding]::new($false)
 $Source=[Console]::ReadLine()
}
if (!$Source -and !$Boxes) { throw 'No input image' }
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
$engine=[Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage([Windows.Globalization.Language]::new($Language))
if(!$engine){exit 21}
# Windows OCR sometimes drops a leading character or a line at an extreme
# character size. Re-read only Chinese text, using one decoded bitmap at a time.
function Invoke-FolioOcrPass($decoder,[double]$scale){
 $transform=New-Object Windows.Graphics.Imaging.BitmapTransform
 $transform.ScaledWidth=[Math]::Max(1,[int]($decoder.PixelWidth*$scale))
 $transform.ScaledHeight=[Math]::Max(1,[int]($decoder.PixelHeight*$scale))
 $bitmap=Wait-WinOperation ($decoder.GetSoftwareBitmapAsync([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8,[Windows.Graphics.Imaging.BitmapAlphaMode]::Premultiplied,$transform,[Windows.Graphics.Imaging.ExifOrientationMode]::RespectExifOrientation,[Windows.Graphics.Imaging.ColorManagementMode]::DoNotColorManage)) ([Windows.Graphics.Imaging.SoftwareBitmap])

 try {
  $res=Wait-WinOperation ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])
  return [pscustomobject]@{Lines=@($res.Lines); Angle=$res.TextAngle; W=$bitmap.PixelWidth; H=$bitmap.PixelHeight}
 } finally { $bitmap.Dispose() }
}

# Normalize rectangles to the original page. Only the explicit preview mode
# returns word boxes. Existing search caches contain text only.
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
  $left=($result.W-$w)/2+$cos*$dx-$sin*$dy
  $top=($result.H-$h)/2+$sin*$dx+$cos*$dy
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
  $x0=[int](100000*($cx-$halfW)/$frame.W); $x1=[int](100000*($cx+$halfW)/$frame.W)
  $y0=[int](100000*($cy-$halfH)/$frame.H); $y1=[int](100000*($cy+$halfH)/$frame.H)
  $encoded=[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes([string]$word.Text))
  [Console]::WriteLine("$index $x0 $y0 $x1 $y1 $encoded")
 }
}

function Read-LocalImage($stream){
 $decoder=Wait-WinOperation ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
 if (!$decoder.PixelWidth -or !$decoder.PixelHeight -or [long]$decoder.PixelWidth * $decoder.PixelHeight -gt 80000000) { exit 22 }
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
 $layout=@(foreach ($line in $first.Lines) { [pscustomobject]@{Raw=$line.Text; Words=@($line.Words); Frame=$first} })
 $outputLines=$original
 if ($Language -like 'zh-*' -and $original.Count -gt 0 -and !$retry) {
  try {
   $repairs=@(Get-FolioOcrRepairs $decoder $first $scale $limit $timer)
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
 if ($Boxes) {
  $count=0
  for ($i=0; $i -lt $layout.Count; $i++) {
   $count+=$layout[$i].Words.Count
   if ($count -gt 5000) { exit 23 }
   Write-FolioWordBoxes $layout[$i].Words $layout[$i].Frame $i
  }
  return
 }
 foreach ($text in $outputLines) { [Console]::WriteLine($text) }
}
if ($Boxes) {
 # Keep the selected page in memory. Paths, recognized content and word
 # coordinates are not written to a file or passed as command-line arguments.
 $memory=New-Object System.IO.MemoryStream
 try {
  $inputStream=[Console]::OpenStandardInput()
  $buffer=New-Object byte[] 32768
  while (($n=$inputStream.Read($buffer,0,$buffer.Length)) -gt 0) {
   if ($memory.Length+$n -gt 16MB) { exit 22 }
   $memory.Write($buffer,0,$n)
  }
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
