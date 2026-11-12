package io.openems.edge.bms.endpoints.strings;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import io.openems.common.OpenemsConstants;
import io.openems.edge.bms.service.strings.model.BmsStringModels.CellData;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Detail;

/** Renders and retains the same authorized live snapshot used for the download. */
final class LiveMeasurementExport {

	enum Format {
		XLSX("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
		PDF("pdf", "application/pdf");

		final String extension;
		final String mediaType;

		Format(String extension, String mediaType) {
			this.extension = extension;
			this.mediaType = mediaType;
		}
	}

	record Result(String filename, String mediaType, byte[] content) {
	}

	record Tables(String title, List<Object[]> overview, List<Object[]> cells) {
	}

	private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'")
			.withZone(ZoneOffset.UTC);
	private static final int[] SUMMARY_COLUMNS = { 42, 215, 300, 420 };
	private static final int[] CELL_COLUMNS = { 42, 87, 155, 239, 320, 385, 447 };

	private LiveMeasurementExport() {
	}

	static Result create(Detail detail, Format format) throws IOException {
		var tables = tables(detail);
		byte[] content = format == Format.XLSX ? spreadsheet(tables) : pdf(tables);
		var filename = "str" + detail.definition().stringIndex() + "-" + FILE_DATE.format(Instant.now()) + "-"
				+ UUID.randomUUID() + "." + format.extension;
		var directory = Path.of(OpenemsConstants.getOpenemsDataDir(), "bms", "measurement-exports");
		Files.createDirectories(directory);
		var temporary = Files.createTempFile(directory, "export-", ".tmp");
		try {
			Files.write(temporary, content);
			Files.move(temporary, directory.resolve(filename), StandardCopyOption.ATOMIC_MOVE);
		} finally {
			Files.deleteIfExists(temporary);
		}
		return new Result(filename, format.mediaType, content);
	}

	static Tables tables(Detail detail) {
		var config = detail.definition();
		var status = detail.calculationStatus();
		if (status == null || status.snapshotTimestamp() == null) {
			throw new IllegalStateException("No measurement snapshot is available for this string");
		}
		boolean stale = status.snapshotStale();
		var values = stale ? null : detail.stringData();
		var frame = detail.monitoring();
		boolean matchingFrame = !stale && frame != null && !frame.stale() && frame.capturedAt() != null
				&& frame.capturedAt().toEpochMilli() == status.snapshotTimestamp();
		var monitored = matchingFrame ? frame.string() : null;
		var byCell = new HashMap<Integer, CellData>();
		detail.cellsData().forEach(cell -> byCell.put(cell.cellId(), cell));
		var cells = new ArrayList<Object[]>();
		cells.add(new Object[] { "Cell", "Voltage (V)", "Temp. (C)", "Resistance (uOhm)", "SoC (%)", "SoH (%)", "Quality" });
		int withReadings = 0;
		for (int id = 1; id <= config.cellQty(); id++) {
			var cell = byCell.get(id);
			String quality = stale ? "STALE" : cell == null ? "UNAVAILABLE" : cell.quality();
			boolean available = "FRESH".equals(quality) || "RETAINED".equals(quality);
			var voltage = available ? finite(cell.voltage()) : null;
			var temperature = available ? finite(cell.temperature()) : null;
			var resistance = available ? finite(cell.internalResistance()) : null;
			if (voltage != null || temperature != null || resistance != null) withReadings++;
			cells.add(new Object[] { id, voltage, temperature, resistance,
					available ? finite(cell.soc()) : null, available ? finite(cell.soh()) : null, quality });
		}

		var voltage = values == null ? null : values.stringVoltage();
		var current = values == null ? null : values.stringCurrent();
		var midpoint = values == null ? null : values.midpointVoltage();
		var overview = new ArrayList<Object[]>();
		overview.add(new Object[] { "String", "str" + config.stringIndex() });
		overview.add(new Object[] { "Measured at (UTC)", Instant.ofEpochMilli(status.snapshotTimestamp()).toString() });
		overview.add(new Object[] { "Quality", stale ? "STALE" : withReadings < config.cellQty() ? "PARTIAL" : "VALID" });
		overview.add(new Object[] { "Operating mode", matchingFrame ? frame.operatingMode().mode().name() : null });
		overview.add(new Object[] { "Configured cells", config.cellQty() });
		overview.add(new Object[] { "Cells with readings", withReadings });
		overview.add(new Object[] { "Rated capacity (Ah)", config.ratedCapacity() });
		overview.add(new Object[] { "Battery voltage (V)", voltage });
		overview.add(new Object[] { "Battery current (A)", current });
		overview.add(new Object[] { "Battery power (W)", monitored != null ? monitored.batteryPowerW()
				: voltage != null && current != null ? voltage * current : null });
		overview.add(new Object[] { "Midpoint voltage (V)", midpoint });
		overview.add(new Object[] { "Left half voltage (V)", midpoint });
		overview.add(new Object[] { "Right half voltage (V)", voltage == null || midpoint == null ? null : voltage - midpoint });
		overview.add(new Object[] { "Float current (A)", monitored == null ? null : monitored.floatCurrentA() });
		overview.add(new Object[] { "Ambient temperature (C)", values == null ? null : values.ambientTemperature() });
		overview.add(new Object[] { "Battery SoC (%)", values == null ? null : values.stringSoC() });
		overview.add(new Object[] { "Battery SoH (%)", values == null ? null : values.stringSoH() });
		overview.add(new Object[] { "Remaining discharge (h)", monitored == null ? null : monitored.remainingDischargeHours() });
		overview.add(new Object[] { "Cell statistics", "Mean", "Minimum", "Maximum" });
		addStats(overview, cells, "Voltage (V)", 1);
		addStats(overview, cells, "Temperature (C)", 2);
		addStats(overview, cells, "Resistance (uOhm)", 3);
		addStats(overview, cells, "SoH (%)", 5);
		return new Tables("Battery measurement - str" + config.stringIndex(), overview, cells);
	}

	private static Number finite(Number value) {
		return value != null && Double.isFinite(value.doubleValue()) ? value : null;
	}

	private static void addStats(List<Object[]> summary, List<Object[]> cells, String label, int index) {
		double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY, sum = 0;
		int minCell = 0, maxCell = 0, count = 0;
		for (var cell : cells) {
			if (!(cell[index] instanceof Number value)) continue;
			double number = value.doubleValue();
			if (number < min) { min = number; minCell = (int) cell[0]; }
			if (number > max) { max = number; maxCell = (int) cell[0]; }
			sum += number;
			count++;
		}
		summary.add(new Object[] { label, count == 0 ? null : sum / count,
				count == 0 ? null : display(min) + " / Cell " + minCell,
				count == 0 ? null : display(max) + " / Cell " + maxCell });
	}

	static byte[] spreadsheet(Tables tables) throws IOException {
		var bytes = new ByteArrayOutputStream();
		try (var zip = new ZipOutputStream(bytes, UTF_8)) {
			entry(zip, "[Content_Types].xml", """
					<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
					<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
					<Default Extension="xml" ContentType="application/xml"/>
					<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
					<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
					<Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
					</Types>""");
			entry(zip, "_rels/.rels", relationships("officeDocument", "xl/workbook.xml"));
			entry(zip, "xl/_rels/workbook.xml.rels", relationships("worksheet", "worksheets/sheet1.xml", "worksheets/sheet2.xml"));
			entry(zip, "xl/workbook.xml", """
					<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
					 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
					<sheets><sheet name="Tổng quan giàn" sheetId="1" r:id="r1"/>
					<sheet name="Chi tiết cell" sheetId="2" r:id="r2"/></sheets></workbook>""");
			entry(zip, "xl/worksheets/sheet1.xml", sheet(tables.overview(), true));
			entry(zip, "xl/worksheets/sheet2.xml", sheet(tables.cells(), false));
		}
		return bytes.toByteArray();
	}

	private static String relationships(String type, String... targets) {
		var xml = new StringBuilder("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
		for (int i = 0; i < targets.length; i++) {
			xml.append("<Relationship Id=\"r").append(i + 1)
					.append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/")
					.append(type).append("\" Target=\"").append(targets[i]).append("\"/>");
		}
		return xml.append("</Relationships>").toString();
	}

	private static String sheet(List<Object[]> rows, boolean overview) {
		var xml = new StringBuilder("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">");
		xml.append(overview
				? "<cols><col min=\"1\" max=\"1\" width=\"32\" customWidth=\"1\"/><col min=\"2\" max=\"4\" width=\"28\" customWidth=\"1\"/></cols>"
				: "<cols><col min=\"1\" max=\"7\" width=\"18\" customWidth=\"1\"/></cols>");
		xml.append("<sheetData>");
		for (int i = 0; i < rows.size(); i++) {
			xml.append("<row r=\"").append(i + 1).append("\">");
			for (int col = 0; col < rows.get(i).length; col++) {
				var value = rows.get(i)[col];
				if (value == null || value instanceof Number number && finite(number) == null) continue;
				xml.append("<c r=\"").append((char) ('A' + col)).append(i + 1).append('"');
				if (value instanceof Number) {
					xml.append("><v>").append(value).append("</v></c>");
				} else {
					xml.append(" t=\"inlineStr\"><is><t>")
							.append(value.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
							.append("</t></is></c>");
				}
			}
			xml.append("</row>");
		}
		return xml.append("</sheetData></worksheet>").toString();
	}

	private static void entry(ZipOutputStream zip, String name, String xml) throws IOException {
		zip.putNextEntry(new ZipEntry(name));
		zip.write(xml.getBytes(UTF_8));
		zip.closeEntry();
	}

	static byte[] pdf(Tables tables) {
		var pages = new ArrayList<String>();
		pages.add(pdfPage(tables.title(), tables.overview(), SUMMARY_COLUMNS, false));
		for (int start = 1; start < tables.cells().size(); start += 37) {
			var page = new ArrayList<Object[]>();
			page.add(tables.cells().getFirst());
			page.addAll(tables.cells().subList(start, Math.min(start + 37, tables.cells().size())));
			pages.add(pdfPage(tables.title() + " - Cell details", page, CELL_COLUMNS, true));
		}
		var objects = new ArrayList<String>();
		objects.add("<< /Type /Catalog /Pages 2 0 R >>");
		var children = new StringBuilder();
		for (int i = 0; i < pages.size(); i++) children.append(4 + i * 2).append(" 0 R ");
		objects.add("<< /Type /Pages /Count " + pages.size() + " /Kids [" + children + "] >>");
		objects.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>");
		for (var stream : pages) {
			int contentId = objects.size() + 2;
			objects.add("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] "
					+ "/Resources << /Font << /F1 3 0 R >> >> /Contents " + contentId + " 0 R >>");
			objects.add("<< /Length " + stream.length() + " >>\nstream\n" + stream + "endstream");
		}
		var output = new StringBuilder("%PDF-1.4\n");
		var offsets = new ArrayList<Integer>();
		for (int i = 0; i < objects.size(); i++) {
			offsets.add(output.length());
			output.append(i + 1).append(" 0 obj\n").append(objects.get(i)).append("\nendobj\n");
		}
		int xref = output.length();
		output.append("xref\n0 ").append(objects.size() + 1).append("\n0000000000 65535 f \n");
		for (int offset : offsets) output.append(String.format(Locale.ROOT, "%010d 00000 n \n", offset));
		return output.append("trailer\n<< /Size ").append(objects.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
				.append(xref).append("\n%%EOF\n").toString().getBytes(UTF_8);
	}

	private static String pdfPage(String title, List<Object[]> rows, int[] columns, boolean cellPage) {
		var stream = new StringBuilder();
		text(stream, 42, 790, 18, title);
		int y = 754;
		for (int index = 0; index < rows.size(); index++) {
			var row = rows.get(index);
			boolean header = cellPage ? index == 0 : "Cell statistics".equals(row[0]);
			stream.append(header ? "0.09 0.20 0.27" : index % 2 == 0 ? "0.94 0.96 0.97" : "1 1 1")
					.append(" rg 38 ").append(y - 5).append(" 518 18 re f\n")
					.append(header ? "1 1 1 rg\n" : "0.12 0.17 0.23 rg\n");
			for (int col = 0; col < row.length; col++) text(stream, columns[col], y, cellPage ? 8 : 10, display(row[col]));
			y -= 18;
		}
		return stream.toString();
	}

	private static String display(Object value) {
		if (value == null) return "-";
		if (value instanceof Number number && finite(number) == null) return "-";
		if (value instanceof Double number) return String.format(Locale.ROOT, "%.3f", number).replaceFirst("\\.?0+$", "");
		return value.toString();
	}

	private static void text(StringBuilder stream, int x, int y, int size, String value) {
		stream.append("BT /F1 ").append(size).append(" Tf ").append(x).append(' ').append(y)
				.append(" Td (").append(value.replaceAll("[^ -~]", "?").replace("\\", "\\\\")
						.replace("(", "\\(").replace(")", "\\)")).append(") Tj ET\n");
	}
}
