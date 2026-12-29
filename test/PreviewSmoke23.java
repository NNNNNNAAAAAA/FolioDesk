// SPDX-License-Identifier: EPL-1.0
import java.awt.Rectangle;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.zip.*;

/** Synthetic slides have reversed ZIP order, known coordinates and a remote relationship to ignore. */
public final class PreviewSmoke23 {
    private static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    private static void add(ZipOutputStream zip, String part, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(part));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
    private static String slide(String text) {
        return "<p:sld xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" "
            + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\">"
            + "<p:cSld><p:spTree><p:sp><p:spPr><a:xfrm><a:off x=\"3048000\" y=\"1714500\"/>"
            + "<a:ext cx=\"6096000\" cy=\"3429000\"/></a:xfrm><a:solidFill><a:srgbClr val=\"245DD5\"/>"
            + "</a:solidFill></p:spPr><p:txBody><a:p><a:r><a:rPr sz=\"2200\" b=\"1\"/><a:t>" + text
            + "</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>";
    }
    private static File deck(Path tmp, boolean external) throws Exception {
        File f=tmp.resolve(external ? "external.pptx" : "deck.pptx").toFile();
        String rel="http://schemas.openxmlformats.org/officeDocument/2006/relationships";
        try (ZipOutputStream zip=new ZipOutputStream(new FileOutputStream(f))) {
            add(zip,"ppt/presentation.xml","<p:presentation xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" xmlns:r=\""+rel+"\">"
                    +"<p:sldIdLst><p:sldId id=\"256\" r:id=\"rB\"/><p:sldId id=\"257\" r:id=\"rA\"/></p:sldIdLst>"
                    +"<p:sldSz cx=\"12192000\" cy=\"6858000\"/></p:presentation>");
            add(zip,"ppt/_rels/presentation.xml.rels","<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    +"<Relationship Id=\"rA\" Target=\"slides/slide1.xml\" Type=\""+rel+"/slide\"/>"
                    +"<Relationship Id=\"rB\" Target=\"slides/slide2.xml\" Type=\""+rel+"/slide\" "
                    +(external ? "TargetMode=\"External\"" : "") +"/></Relationships>");
            add(zip,"ppt/slides/slide1.xml",slide("採購合同  Ａ－４８２０．３０５"));
            add(zip,"ppt/slides/slide2.xml",slide("第一页"));
        }
        return f;
    }
    public static void main(String[] args) throws Exception {
        Path tmp=Files.createTempDirectory("slides-").toRealPath();
        System.setProperty("desk.home",tmp.toString());
        DeskLibrary.cfg=DeskStart.Config.load();
        File file=deck(tmp,false);
        VisualPage page=DocumentRenderer.render(file,0,"采购合同",true);
        expect(page.page==2 && page.total==2 && page.matches.size()==1,"slide order and traditional Chinese");
        Rectangle box=page.matches.get(0).boxes.get(0);
        expect(box.x >= page.image.getWidth()/4 && box.y >= page.image.getHeight()/4-1 && box.width>50 && box.height>10,"hit location");
        expect((page.image.getRGB(page.image.getWidth()/2,page.image.getHeight()/2)&0xffffff)==0x245DD5,"shape fill");
        page=DocumentRenderer.render(file,0,"A-4820.305",true);
        expect(page.page==2 && !page.matches.get(0).boxes.isEmpty(),"full-width identifier");
        page=DocumentRenderer.render(file,1,"采购合同",true);
        expect(page.page==1 && page.matches.size()==1,"switch slides");
        DeskLibrary.cfg.hanVariants=false;
        expect(DocumentRenderer.render(file,0,"采购合同",true).matches.isEmpty(),"literal preference");
        try { DocumentRenderer.render(deck(tmp,true),0,"采购",true); throw new AssertionError("external slide"); }
        catch (IOException expected) {}
        DeskLibrary.cfg.hanVariants=true;
        PreviewText p=PreviewText.excerpt("样例","采购合同，採購合同","采购合同",null);
        expect(p.ranges.size()==2 && p.ranges.get(1)[0]==5,"original text offsets");
        System.out.println("PASS: native PPTX placement and order, variant highlights, ID forms, no external slides");
    }
}
