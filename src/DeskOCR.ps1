# SPDX-License-Identifier: EPL-1.0
param([string]$Source,[string]$Language)
$ErrorActionPreference='Stop'
if (!$Source) {
 [Console]::InputEncoding=[Text.UTF8Encoding]::new($false)
 $Source=[Console]::ReadLine()
}
if (!$Source) { throw 'No input image' }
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

# Normalize all word rectangles to coordinates of the original page. Never
# send word boxes or alternative readings to the caller or to the OCR cache.
function Get-FolioOcrLines($result,[double]$scale){
 $lines=@($result.Lines)
 if ($lines.Count -gt 128 -or [Math]::Abs([double]$result.Angle) -gt 10) { return }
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
   Raw=$line.Text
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
  $match=-1; $insert=$baseRows.Count; $blocked=$false
  for ($i=0; $i -lt $baseRows.Count; $i++) {
   $row=$baseRows[$i]
   $overlap=[Math]::Min($line.Bottom,$row.Bottom)-[Math]::Max($line.Top,$row.Top)
   if ($overlap -le 0) {
    if ($row.Top -ge $line.Bottom -and $insert -eq $baseRows.Count) { $insert=$i }
    if ($row.Bottom -le $line.Top -and $insert -ne $baseRows.Count) { $blocked=$true; break }
    continue
   }
   $horizontal=[Math]::Min($line.Right,$row.Right)-[Math]::Max($line.Left,$row.Left)
   if ($match -ge 0 -or $overlap -lt 0.55*[Math]::Max($row.Height,$line.Height) -or
       $horizontal -lt 0.75*$row.Width -or !(Test-FolioOcrExtension $row.Key $line.Key)) {
    $blocked=$true; break
   }
   $match=$i
  }
  if ($blocked) { continue }
  if ($match -lt 0) {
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
  [pscustomobject]@{Line=$line; Replace=$match; Insert=$insert}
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
 } else { return }
 if ($timer.ElapsedMilliseconds -gt 2500) { return }
 $second=Invoke-FolioOcrPass $decoder $secondScale
 $more=@(Get-FolioOcrLines $second $secondScale)
 if (!$more.Count -or $more.Count -ne @($second.Lines).Count) { return }
 $candidates=@(Get-FolioOcrCandidates $rows $more)
 if (!$candidates.Count -or $timer.ElapsedMilliseconds -gt 4500) { return }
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

function Read-LocalImage($stream){
 $decoder=Wait-WinOperation ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
 if (!$decoder.PixelWidth -or !$decoder.PixelHeight -or [long]$decoder.PixelWidth * $decoder.PixelHeight -gt 80000000) { exit 22 }
 $max=[Math]::Min(2300,[int][Windows.Media.Ocr.OcrEngine]::MaxImageDimension)

 $limit=$max/[Math]::Max($decoder.PixelWidth,$decoder.PixelHeight)
 $scale=[Math]::Min(1.0,$limit)
 $timer=[Diagnostics.Stopwatch]::StartNew()
 $first=Invoke-FolioOcrPass $decoder $scale
 $original=@(foreach($line in $first.Lines){$line.Text})
 $outputLines=$original
 if ($Language -like 'zh-*' -and $original.Count -gt 0) {
  try {
   $repairs=@(Get-FolioOcrRepairs $decoder $first $scale $limit $timer)
   if ($repairs.Count) {
    $replace=@{}; $insert=@{}
    foreach ($fix in $repairs) {
     if ($fix.Replace -ge 0) {
      if ($replace.ContainsKey($fix.Replace)) { throw 'Ambiguous line' }
      $replace[$fix.Replace]=$fix.Line.Raw
     } else {
      if ($insert.ContainsKey($fix.Insert)) { throw 'Ambiguous insertion' }
      $insert[$fix.Insert]=$fix.Line.Raw
     }
    }
    $outputLines=@(for ($i=0; $i -le $original.Count; $i++) {
     if ($insert.ContainsKey($i)) { $insert[$i] }
     if ($i -lt $original.Count) {
      if ($replace.ContainsKey($i)) { $replace[$i] } else { $original[$i] }
     }
    })
   }
  } catch {
   # Optional passes must never replace good primary text with an error.
   $outputLines=$original
  }
 }
 foreach ($text in $outputLines) { [Console]::WriteLine($text) }
}
$file=Wait-WinOperation ([Windows.Storage.StorageFile]::GetFileFromPathAsync($Source)) ([Windows.Storage.StorageFile])
$stream=Wait-WinOperation ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
 try{Read-LocalImage $stream}finally{$stream.Dispose()}
exit 0
