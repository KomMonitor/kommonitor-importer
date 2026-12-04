package org.n52.kommonitor.importer.converter;

import org.w3c.dom.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.*;
import javax.xml.transform.*;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.*;
import java.util.*;

/** Offline XML preparation and preservation of repeated polygon properties before GeoTools decoding. */
final class WfsPolygonProperties {
    private static final String GML="http://www.opengis.net/gml";
    private WfsPolygonProperties() {}

    static InputStream normalize(InputStream source,String encoding,boolean ignoreSchemaHints) throws Exception {
        var factory=DocumentBuilderFactory.newInstance();factory.setNamespaceAware(true);factory.setXIncludeAware(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities",false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        var builder=factory.newDocumentBuilder();builder.setEntityResolver((publicId,systemId)->{throw new org.xml.sax.SAXException("External XML resources denied");});
        // Analysis admission bounds source bytes; keep its deadline active during DOM input too.
        var checked=new FilterInputStream(source) {
            @Override public int read() throws IOException {org.n52.kommonitor.importer.analysis.AnalysisBudget.check();return super.read();}
            @Override public int read(byte[] bytes,int offset,int length) throws IOException {org.n52.kommonitor.importer.analysis.AnalysisBudget.check();return super.read(bytes,offset,length);}
        };
        var document=builder.parse(checked);
        if(!"FeatureCollection".equals(document.getDocumentElement().getLocalName())
                ||!"http://www.opengis.net/wfs".equals(document.getDocumentElement().getNamespaceURI())) throw new org.xml.sax.SAXException("WFS FeatureCollection required");
        if(ignoreSchemaHints) {
            var elements=document.getElementsByTagName("*");
            for(int i=0;i<elements.getLength();i++) {
                var element=(Element)elements.item(i);
                org.n52.kommonitor.importer.analysis.AnalysisBudget.check();
                if(XMLConstants.W3C_XML_SCHEMA_NS_URI.equals(element.getNamespaceURI())||"http://www.w3.org/2001/XInclude".equals(element.getNamespaceURI())) throw new org.xml.sax.SAXException("External XML instructions denied");
                element.removeAttributeNS(XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI,"schemaLocation");
                element.removeAttributeNS(XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI,"noNamespaceSchemaLocation");
            }
        }
        // boundedBy is geometry metadata, not a user attribute. Its CRS is not JSON serializable.
        var bounds=document.getElementsByTagNameNS(GML,"boundedBy");
        while(bounds.getLength()>0){var bound=bounds.item(0);bound.getParentNode().removeChild(bound);}
        // Snapshot before moving nodes, since DOM NodeLists are live.
        List<Element> polygons=new ArrayList<>();var nodes=document.getElementsByTagNameNS(GML,"Polygon");
        for(int i=0;i<nodes.getLength();i++)polygons.add((Element)nodes.item(i));
        Map<Node,Map<String,List<Element>>> groups=new IdentityHashMap<>();
        for(Element polygon:polygons) {
            if(!(polygon.getParentNode() instanceof Element property)||GML.equals(property.getNamespaceURI()))continue;
            long children=0;for(Node child=property.getFirstChild();child!=null;child=child.getNextSibling())if(child instanceof Element)children++;
            if(children!=1)continue;
            groups.computeIfAbsent(property.getParentNode(),k->new LinkedHashMap<>())
                    .computeIfAbsent(property.getNamespaceURI()+"|"+property.getLocalName(),k->new ArrayList<>()).add(property);
        }
        Set<String> multiProperties=new HashSet<>();
        for(var byName:groups.values())for(var properties:byName.values())if(properties.size()>1)multiProperties.add(propertyKey(properties.get(0)));
        // Keep a consistent geometry binding across all features of the same application type.
        for(var byName:groups.values())for(var properties:byName.values())if(multiProperties.contains(propertyKey(properties.get(0)))) {
            var first=properties.get(0);var multi=document.createElementNS(GML,"gml:MultiPolygon");
            var polygon=(Element)first.getElementsByTagNameNS(GML,"Polygon").item(0);
            if(polygon.hasAttribute("srsName"))multi.setAttribute("srsName",polygon.getAttribute("srsName"));
            for(var property:properties) {
                var part=(Element)property.getElementsByTagNameNS(GML,"Polygon").item(0);
                var member=document.createElementNS(GML,"gml:polygonMember");member.appendChild(part);multi.appendChild(member);
                if(property!=first)property.getParentNode().removeChild(property);
            }
            first.appendChild(multi);
        }
        var transformers=TransformerFactory.newInstance();transformers.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
        transformers.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");transformers.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET,"");
        var transformer=transformers.newTransformer();transformer.setOutputProperty(OutputKeys.ENCODING,encoding==null?"UTF-8":encoding);
        var bytes=new ByteArrayOutputStream();transformer.transform(new DOMSource(document),new StreamResult(bytes));
        return new ByteArrayInputStream(bytes.toByteArray());
    }
    private static String propertyKey(Element property) {
        var feature=(Element)property.getParentNode();
        return feature.getNamespaceURI()+"|"+feature.getLocalName()+"/"+property.getNamespaceURI()+"|"+property.getLocalName();
    }
}
