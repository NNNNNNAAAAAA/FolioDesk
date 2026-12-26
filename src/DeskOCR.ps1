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
function Read-LocalImage($stream){
 $decoder=Wait-WinOperation ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
 if (!$decoder.PixelWidth -or !$decoder.PixelHeight -or [long]$decoder.PixelWidth * $decoder.PixelHeight -gt 80000000) { exit 22 }
 $max=[Math]::Min(2300,[int][Windows.Media.Ocr.OcrEngine]::MaxImageDimension)
 $scale=[Math]::Min(1.0,$max/[Math]::Max($decoder.PixelWidth,$decoder.PixelHeight))
 $transform=New-Object Windows.Graphics.Imaging.BitmapTransform
 $transform.ScaledWidth=[Math]::Max(1,[int]($decoder.PixelWidth*$scale))
 $transform.ScaledHeight=[Math]::Max(1,[int]($decoder.PixelHeight*$scale))
 $bitmap=Wait-WinOperation ($decoder.GetSoftwareBitmapAsync([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8,[Windows.Graphics.Imaging.BitmapAlphaMode]::Premultiplied,$transform,[Windows.Graphics.Imaging.ExifOrientationMode]::RespectExifOrientation,[Windows.Graphics.Imaging.ColorManagementMode]::DoNotColorManage)) ([Windows.Graphics.Imaging.SoftwareBitmap])
 try{
  $res=Wait-WinOperation ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])
  foreach($line in $res.Lines){[Console]::WriteLine($line.Text)}
 }finally{$bitmap.Dispose()}
}
$file=Wait-WinOperation ([Windows.Storage.StorageFile]::GetFileFromPathAsync($Source)) ([Windows.Storage.StorageFile])
$stream=Wait-WinOperation ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
 try{Read-LocalImage $stream}finally{$stream.Dispose()}
exit 0
