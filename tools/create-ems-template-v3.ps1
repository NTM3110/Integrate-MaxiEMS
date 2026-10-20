$ErrorActionPreference = 'Stop'

$source = 'C:\Users\ASUS\Downloads\EMS_SCADA_Data_Collection_Full_v2.xlsx'
$target = 'C:\Users\ASUS\Downloads\EMS_SCADA_Data_Collection_Full_v3.xlsx'
$xlOpenXMLWorkbook = 51
$xlUp = -4162

function Set-HeaderStyle($sheet, $lastColumn) {
	$header = $sheet.Range($sheet.Cells.Item(1, 1), $sheet.Cells.Item(1, $lastColumn))
	$header.Font.Bold = $true
	$header.Font.Color = 0xFFFFFF
	$header.Interior.Color = 0x8B4513
	$header.WrapText = $true
	$header.HorizontalAlignment = -4108
	$header.VerticalAlignment = -4108
	$header.RowHeight = 34
	$sheet.Application.ActiveWindow.SplitRow = 1
	$sheet.Application.ActiveWindow.FreezePanes = $true
	$sheet.Range($sheet.Cells.Item(1, 1), $sheet.Cells.Item(1, $lastColumn)).AutoFilter() | Out-Null
}

function Set-Headers($sheet, [string[]]$headers) {
	for ($column = 1; $column -le $headers.Count; $column++) {
		$sheet.Cells.Item(1, $column).Value2 = $headers[$column - 1]
	}
	Set-HeaderStyle $sheet $headers.Count
	$sheet.Cells.EntireColumn.ColumnWidth = 18
	$sheet.Columns.Item(1).ColumnWidth = 14
	$sheet.UsedRange.VerticalAlignment = -4160
}

function Add-Sheet($workbook, $name, [string[]]$headers) {
	$sheet = $workbook.Worksheets.Add([System.Reflection.Missing]::Value, $workbook.Worksheets.Item($workbook.Worksheets.Count))
	$sheet.Name = $name
	$sheet.Activate()
	Set-Headers $sheet $headers
	return $sheet
}

function Set-Row($sheet, $row, [object[]]$values) {
	for ($column = 1; $column -le $values.Count; $column++) {
		$value = $values[$column - 1]
		$sheet.Cells.Item($row, $column).Value2 = if ($null -eq $value) { '' } else { [string]$value }
	}
}

function Add-ValidationList($range, $values) {
	$range.Validation.Delete()
	$range.Validation.Add(3, 1, 1, ($values -join ','))
	$range.Validation.IgnoreBlank = $true
	$range.Validation.InCellDropdown = $true
}

$excel = New-Object -ComObject Excel.Application
try {
	$excel.Visible = $false
	$excel.DisplayAlerts = $false
	$excel.AutomationSecurity = 3
	$workbook = $excel.Workbooks.Open($source, 0)
	$workbook.SaveAs($target, $xlOpenXMLWorkbook)

	# README
	$readme = $workbook.Worksheets.Item('README')
	$readme.Cells.Item(1, 1).Value2 = 'EMS / SCADA – Standard Data Collection Workbook v3'
	$readmeRows = @(
		@('Requirement_Profile', 'Quy định tag bắt buộc theo topology và use case; tránh coi mọi tag Core là bắt buộc cho mọi thiết bị.'),
		@('Device_Spec', 'Thông số tĩnh, capability và rating của inverter/PCS theo model/firmware.'),
		@('Battery_Spec', 'Thông số pin/BMS, topology, giới hạn tĩnh và chính sách SOC.'),
		@('Site_Config_Topology', 'Sơ đồ site, meter/PCC, quyền nhập-xuất lưới, EPS, máy phát và mục tiêu tối ưu.'),
		@('Modbus_Profile', 'Cấu hình truyền thông mặc định theo model; Vendor_Mapping chỉ ghi override nếu khác.'),
		@('Control_Capability', 'Chuỗi lệnh, prerequisite, readback, timeout, watchdog, persistence và fallback.'),
		@('External_Data_Optimization', 'Nguồn tariff, forecast và policy cho bài toán tối ưu; không phải register inverter.'),
		@('Readiness_Matrix', 'Cổng đánh giá Monitoring, Shadow, Closed-loop, Zero-export, TOU và Backup.'),
		@('Quy tắc v3', 'Không đánh dấu Ready nếu còn Missing/Mapped-Verify ở tag bắt buộc hoặc chưa có bằng chứng Test_Log.'),
		@('Byte/Word order', 'Là trường cấu trúc bắt buộc cho dữ liệu nhiều word; không chỉ ghi trong Notes.')
	)
	$row = 10
	foreach ($entry in $readmeRows) { Set-Row $readme $row $entry; $row++ }
	$readme.Columns.Item('A:B').AutoFit() | Out-Null

	# Standard data model metadata columns.
	$standard = $workbook.Worksheets.Item('Standard_Data_Model')
	$standardHeaders = @('Tag Class', 'Data Source', 'Applicability', 'Phase Applicability', 'Requirement Profile', 'Fallback Source', 'Normalized Unit', 'Normalized Sign Convention', 'Nullable')
	for ($index = 0; $index -lt $standardHeaders.Count; $index++) {
		$standard.Cells.Item(1, 14 + $index).Value2 = $standardHeaders[$index]
	}
	$lastStandardRow = $standard.Cells.Item($standard.Rows.Count, 1).End($xlUp).Row
	for ($r = 2; $r -le $lastStandardRow; $r++) {
		$access = [string]$standard.Cells.Item($r, 9).Value2
		$category = [string]$standard.Cells.Item($r, 2).Value2
		$tag = [string]$standard.Cells.Item($r, 4).Value2
		$tagClass = if ($access -match 'Write') { 'Command/Config' } elseif ($category -eq 'Alarm') { 'Alarm/Status' } elseif ($access -eq 'Derived') { 'Derived' } else { 'Telemetry/Status' }
		$sourceName = if ($category -match 'Battery') { 'BMS/Inverter' } elseif ($category -match 'Meter') { 'Meter/CT' } elseif ($category -match 'Control') { 'EMS/Inverter' } elseif ($category -match 'Asset') { 'Site Config/Device' } else { 'Inverter/Device' }
		$applicability = if ($tag -match 'generator') { 'Generator-equipped' } elseif ($tag -match '^grid|^meter') { 'Grid-connected' } elseif ($tag -match '^pv') { 'PV-equipped' } else { 'All/Conditional' }
		$phase = if ($tag -match '_l2|_l3') { '3P' } elseif ($tag -match '_l1') { '1P/3P' } else { 'Both' }
		$standard.Cells.Item($r, 14).Value2 = $tagClass
		$standard.Cells.Item($r, 15).Value2 = $sourceName
		$standard.Cells.Item($r, 16).Value2 = $applicability
		$standard.Cells.Item($r, 17).Value2 = $phase
		$standard.Cells.Item($r, 18).Value2 = [string]$standard.Cells.Item($r, 12).Value2
		$standard.Cells.Item($r, 22).Value2 = if ([string]$standard.Cells.Item($r, 10).Value2 -eq 'Core') { 'No/Conditional' } else { 'Yes' }
		$unit = switch -Regex ($tag) {
			'control\.export_limit|control\.import_limit|control\.active_power_limit' { 'kW'; break }
			'control\.ramp_rate' { 'kW/s'; break }
			'control\.soc_min|control\.soc_max|battery\.reserve_soc' { '%'; break }
			'voltage' { 'V'; break }
			'current' { 'A'; break }
			'frequency' { 'Hz'; break }
			'soc|soh|efficiency' { '%'; break }
			'power_factor' { 'ratio'; break }
			'energy' { 'kWh'; break }
			'reactive_power' { 'kvar'; break }
			'apparent_power' { 'kVA'; break }
			'power|rated_power' { 'kW'; break }
			'temperature' { '°C'; break }
			default { '' }
		}
		$sign = switch -Regex ($tag) {
			'^battery\.(current|power)$' { '+ discharge; - charge'; break }
			'^(grid|meter)\.(active_power|power)' { '+ import; - export'; break }
			'^(grid|meter)\.current_' { 'non-negative RMS magnitude'; break }
			'^pcs\.ac_current_' { 'non-negative RMS magnitude'; break }
			'^battery\.max_(charge|discharge)_(power|current)$' { 'non-negative capability magnitude'; break }
			'^control\.(charge|discharge)_current_limit$' { 'non-negative limit magnitude'; break }
			'^control\.(export|import|active_power)_limit$' { 'non-negative limit magnitude'; break }
			'^control\.ramp_rate$' { 'non-negative rate magnitude'; break }
			'^load\..*power|^eps\..*power' { '+ consumption'; break }
			'^pv\..*power|^pcs\.active_power' { '+ generation/output'; break }
			'control\.battery_power_setpoint' { '+ discharge; - charge'; break }
			default { '' }
		}
		$standard.Cells.Item($r, 20).Value2 = $unit
		$standard.Cells.Item($r, 21).Value2 = $sign
	}

	$newTags = @(
		@('Battery / BMS','Permission','battery.charge_allowed','Cho phép sạc','Charge Allowed','BMS đang cho phép sạc','Boolean','Read','Core','Fast','Closed-loop interlock','Safety/Status','BMS/Inverter','All storage','Both','Closed-loop; Backup','','bool','','No'),
		@('Battery / BMS','Permission','battery.discharge_allowed','Cho phép xả','Discharge Allowed','BMS đang cho phép xả','Boolean','Read','Core','Fast','Closed-loop interlock','Safety/Status','BMS/Inverter','All storage','Both','Closed-loop; Backup','','bool','','No'),
		@('Battery / BMS','Limits','battery.charge_voltage_limit','Giới hạn điện áp sạc','Charge Voltage Limit','Giới hạn điện áp sạc động từ BMS','Number','Read','Core','Fast','Dispatch constraint','Telemetry','BMS/Inverter','All storage','Both','Closed-loop','','V','','No/Conditional'),
		@('Battery / BMS','Limits','battery.discharge_voltage_limit','Giới hạn điện áp xả','Discharge Voltage Limit','Giới hạn điện áp xả động từ BMS','Number','Read','Core','Fast','Dispatch constraint','Telemetry','BMS/Inverter','All storage','Both','Closed-loop','','V','','No/Conditional'),
		@('Battery / BMS','Protection','battery.protection_active','Bảo vệ pin đang kích hoạt','Battery Protection Active','Có bảo vệ BMS đang hoạt động','Boolean/Bitfield','Read','Core','Fast','Safety interlock','Alarm/Status','BMS/Inverter','All storage','Both','Closed-loop; Backup','','bool/bitfield','','No'),
		@('Battery / BMS','Protection','battery.fault_active','Lỗi pin đang hoạt động','Battery Fault Active','Có lỗi pin/BMS đang hoạt động','Boolean','Read','Core','Fast','Safety interlock','Alarm/Status','BMS/Inverter','All storage','Both','Monitoring; Closed-loop','','bool','','No'),
		@('Battery / BMS','SOC','battery.reserve_soc','SOC dự phòng','Reserve SOC','SOC phải giữ cho backup/chính sách site','Number','Read/Write','Core','On Change','Backup reserve','Config','Inverter/Site Config','Backup/Storage','Both','Closed-loop; Backup','Site policy','%','','No/Conditional'),
		@('Battery / BMS','Capacity','battery.usable_capacity','Dung lượng pin khả dụng','Usable Battery Capacity','Dung lượng khả dụng cho optimizer','Number','Read/Config','Core','Startup','SOC trajectory','Capability/Config','BMS/Site Config','All storage','Both','Shadow; Closed-loop','Battery spec','kWh','','No'),
		@('Grid','Status','grid.available','Trạng thái lưới khả dụng','Grid Available','Lưới hợp lệ để kết nối/vận hành','Boolean','Read','Core','Fast','Safety interlock','Safety/Status','Inverter/Meter','Grid-connected','Both','Monitoring; Closed-loop; TOU','','bool','','No'),
		@('Grid','Relay','grid.relay_status','Trạng thái relay lưới','Grid Relay Status','Trạng thái relay/contactor đấu lưới','Enum','Read','Recommended','Fast','Safety interlock','Safety/Status','Inverter','Grid-connected','Both','Closed-loop; Backup','','enum','','Yes'),
		@('Meter / CT','Quality','meter.data_valid','Dữ liệu meter hợp lệ','Meter Data Valid','Dữ liệu meter đủ mới và hợp lệ','Boolean','Derived/Read','Core','Fast','Zero-export interlock','Derived/Status','EMS/Meter','Grid-connected','Both','Zero-export; Peak shaving','','bool','','No'),
		@('Meter / CT','Quality','meter.measurement_age','Tuổi dữ liệu meter','Meter Measurement Age','Thời gian từ mẫu meter gần nhất','Number','Derived','Core','Fast','Stale-data interlock','Derived','EMS','Grid-connected','Both','Zero-export; Peak shaving','','ms','','No'),
		@('EPS / Backup','Status','eps.status','Trạng thái EPS','EPS Status','Trạng thái cổng backup/EPS','Enum','Read','Core','Fast','Backup control','Status','Inverter','EPS-equipped','Both','Backup','','enum','','No'),
		@('EPS / Backup','Power','eps.active_power_total','Tổng công suất EPS','EPS Active Power Total','Tổng công suất tải tại cổng EPS','Number','Read','Core','Fast','Backup dispatch','Telemetry','Inverter','EPS-equipped','Both','Backup','','kW','+ consumption','No'),
		@('EPS / Backup','Frequency','eps.frequency','Tần số EPS','EPS Frequency','Tần số đầu ra EPS','Number','Read','Core','Fast','Backup protection','Telemetry','Inverter','EPS-equipped','Both','Backup','','Hz','','No'),
		@('EPS / Backup','Load','eps.load_percent','Phần trăm tải EPS','EPS Load Percentage','Mức tải cổng EPS theo định mức','Number','Read','Recommended','Fast','Overload avoidance','Telemetry','Inverter','EPS-equipped','Both','Backup','','%','','Yes'),
		@('Control','Authority','control.authority_status','Trạng thái quyền điều khiển','Control Authority Status','EMS có đang nắm quyền điều khiển','Enum','Read','Core','Fast','Closed-loop gate','Status','Inverter','Remote-control capable','Both','Closed-loop','','enum','','No'),
		@('Control','Authority','control.remote_enabled','Cho phép điều khiển từ xa','Remote Control Enabled','Thiết bị đang cho phép lệnh remote','Boolean','Read/Write','Core','On Change','Closed-loop gate','Command/Status','Inverter','Remote-control capable','Both','Closed-loop','','bool','','No'),
		@('Control','Battery','control.requested_battery_power','Công suất pin yêu cầu','Requested Battery Power','Setpoint EMS đã yêu cầu','Number','Derived/Write','Core','Fast','Dispatch audit','Command','EMS','Direct-setpoint capable','Both','Closed-loop','','kW','+ discharge; - charge','No'),
		@('Control','Battery','control.applied_battery_power','Công suất pin đã áp dụng','Applied Battery Power','Setpoint thiết bị đã chấp nhận/áp dụng','Number','Read','Core','Fast','Command readback','Status','Inverter','Direct-setpoint capable','Both','Closed-loop','','kW','+ discharge; - charge','No'),
		@('Control','Command','control.last_command_status','Trạng thái lệnh gần nhất','Last Command Status','Accepted, rejected, timeout hoặc unknown','Enum','Derived/Read','Core','Fast','Command supervision','Status','EMS/Inverter','Remote-control capable','Both','Closed-loop','','enum','','No'),
		@('Control','Command','control.heartbeat','Heartbeat điều khiển','Control Heartbeat','Heartbeat duy trì quyền điều khiển','Integer/Boolean','Read/Write','Conditional','Fast','Watchdog','Command','EMS/Inverter','Heartbeat-capable','Both','Closed-loop','','raw','','Yes'),
		@('Control','Battery','control.charge_enable','Cho phép sạc','Charge Enable','Cho phép inverter sạc pin','Boolean','Read/Write','Core','On Change','Dispatch','Command/Config','Inverter','Storage','Both','Closed-loop; TOU','','bool','','No/Conditional'),
		@('Control','Battery','control.discharge_enable','Cho phép xả','Discharge Enable','Cho phép inverter xả pin','Boolean','Read/Write','Core','On Change','Dispatch','Command/Config','Inverter','Storage','Both','Closed-loop; TOU','','bool','','No/Conditional'),
		@('Control','Grid','control.grid_charge_enable','Cho phép sạc từ lưới','Grid Charge Enable','Cho phép dùng lưới sạc pin','Boolean','Read/Write','Conditional','On Change','TOU','Command/Config','Inverter','Grid-connected storage','Both','TOU','','bool','','Yes'),
		@('Control','Grid','control.discharge_to_grid_enable','Cho phép xả lên lưới','Discharge To Grid Enable','Cho phép pin phát công suất lên lưới','Boolean','Read/Write','Conditional','On Change','Export policy','Command/Config','Inverter','Grid-connected storage','Both','TOU; Export','','bool','','Yes'),
		@('Control','Grid','control.import_limit','Giới hạn nhập lưới','Grid Import Limit','Giới hạn công suất nhập tại PCC','Number','Read/Write','Conditional','On Change','Peak shaving','Command/Config','Inverter/EMS','Grid-connected','Both','Peak shaving','','kW','positive magnitude','Yes'),
		@('Control','Ramp','control.ramp_rate','Giới hạn tốc độ thay đổi','Control Ramp Rate','Tốc độ thay đổi setpoint tối đa','Number','Read/Write/Config','Core','On Change','Safe dispatch','Config','Inverter/EMS','Remote-control capable','Both','Closed-loop','','kW/s','','No/Conditional'),
		@('Control','Watchdog','control.watchdog_status','Trạng thái watchdog','Control Watchdog Status','Watchdog điều khiển còn hiệu lực','Enum','Read/Derived','Core','Fast','Fail-safe','Status','Inverter/EMS','Remote-control capable','Both','Closed-loop','','enum','','No')
	)
	$id = [int]$standard.Cells.Item($lastStandardRow, 1).Value2
	foreach ($tag in $newTags) {
		$id++; $lastStandardRow++
		# Existing columns A:M include Notes. New tag definitions intentionally keep
		# metadata separate, so insert an explicit blank Notes cell before Tag Class.
		$alignedTag = @($tag[0..10]) + @('') + @($tag[11..($tag.Count - 1)])
		Set-Row $standard $lastStandardRow (@($id) + $alignedTag)
	}
	Set-HeaderStyle $standard 22
	$standard.Range('N:V').ColumnWidth = 18
	Add-ValidationList $standard.Range("N2:N$lastStandardRow") @('Telemetry','Telemetry/Status','Status','Safety/Status','Alarm/Status','Command','Command/Config','Config','Capability/Config','Derived','Derived/Status')
	Add-ValidationList $standard.Range("Q2:Q$lastStandardRow") @('1P','3P','1P/3P','Both')

	# Vendor mapping: explicit machine-readable register metadata.
	$mapping = $workbook.Worksheets.Item('Vendor_Mapping')
	$mappingHeaders = @('Address Base','Protocol Offset','Byte Order','Word Order','Signedness','Bit Length','Invalid/Sentinel Values','Raw Min','Raw Max','Engineering Min','Engineering Max','Default Value','Formula/Transform','First Supported Firmware','Last Supported Firmware','Applicable Models','Capability Required','Derived','Derivation Formula','Fallback Register')
	for ($index = 0; $index -lt $mappingHeaders.Count; $index++) { $mapping.Cells.Item(1, 31 + $index).Value2 = $mappingHeaders[$index] }
	$lastMappingRow = $mapping.Cells.Item($mapping.Rows.Count, 1).End($xlUp).Row
	for ($r = 2; $r -le $lastMappingRow; $r++) {
		$mapping.Cells.Item($r, 48).Value2 = 'No'
	}
	# Add placeholders for every new canonical tag.
	$nextMappingId = [int]$mapping.Cells.Item($lastMappingRow, 1).Value2
	foreach ($tag in $newTags) {
		$lastMappingRow++; $nextMappingId++
		$mapping.Cells.Item($lastMappingRow, 1).Value2 = [string]$nextMappingId
		$mapping.Cells.Item($lastMappingRow, 5).Value2 = $tag[2]
		$mapping.Cells.Item($lastMappingRow, 24).Value2 = 'Unknown'
		$mapping.Cells.Item($lastMappingRow, 25).Value2 = 'Not checked'
		$mapping.Cells.Item($lastMappingRow, 48).Value2 = 'No'
	}
	Set-HeaderStyle $mapping 50
	$mapping.Range('AE:AX').ColumnWidth = 18
	Add-ValidationList $mapping.Range("AE2:AE$lastMappingRow") @('0-based','1-based','4xxxx reference','Unknown','N/A')
	Add-ValidationList $mapping.Range("AG2:AG$lastMappingRow") @('AB','BA','N/A','Unknown')
	Add-ValidationList $mapping.Range("AH2:AH$lastMappingRow") @('ABCD','CDAB','BADC','DCBA','N/A','Unknown')
	Add-ValidationList $mapping.Range("AI2:AI$lastMappingRow") @('Signed','Unsigned','N/A','Unknown')
	Add-ValidationList $mapping.Range("AV2:AV$lastMappingRow") @('Yes','No')

	# Requirement profiles.
	$requirements = Add-Sheet $workbook 'Requirement_Profile' @('Profile','Applicability / Topology','Required Standard Tag or Capability','Requirement Level','Fallback Allowed','Fallback Rule','Blocking If Missing','Rationale','Notes')
	$requirementRows = @(
		@('Monitoring','All','device.operating_state','Required','No','','Yes','Không giám sát được trạng thái vận hành',''),
		@('Monitoring','Storage','battery.soc; battery.voltage; battery.current; battery.power','Required','Conditional','Power có thể derived từ V×I sau khi xác minh dấu','Yes','Telemetry pin cơ bản',''),
		@('Shadow','Storage','battery.usable_capacity; battery.soc; battery.power','Required','Conditional','Capacity có thể từ Battery_Spec','Yes','Tính trajectory và setpoint giả lập',''),
		@('Closed-loop','Storage','battery.charge_allowed; battery.discharge_allowed; battery.protection_active','Required','No','','Yes','Interlock BMS',''),
		@('Closed-loop','Direct-setpoint capable','control.authority_status; control.requested_battery_power; control.applied_battery_power','Required','No','','Yes','Giám sát quyền và readback lệnh',''),
		@('Closed-loop','All','Control_Capability verified; Test_Log write/fallback passed','Required','No','','Yes','Semantics lệnh phải có bằng chứng',''),
		@('Zero-export','Grid-connected','meter.active_power_total; meter.data_valid; meter.measurement_age; control.export_limit','Required','No','','Yes','Closed-loop tại PCC',''),
		@('TOU','Grid-connected storage','external.import_tariff; control.soc_min; control.soc_max; control.grid_charge_enable; control.discharge_to_grid_enable','Required','No','','Yes','Ràng buộc kinh tế, SOC và quyền trao đổi lưới','External input ID: import_tariff'),
		@('Backup','EPS-equipped','battery.reserve_soc; eps.status; eps.active_power_total','Required','Conditional','EPS power có thể từ meter riêng đã xác minh','Yes','Bảo đảm tải ưu tiên','')
	)
	$r = 2; foreach ($entry in $requirementRows) { Set-Row $requirements $r $entry; $r++ }

	# Static specs and topology.
	$deviceSpec = Add-Sheet $workbook 'Device_Spec' @('Device Spec ID','Vendor','Model / Series','Serial Number','Firmware Version','Protocol Version','System Type','Phase Count','MPPT Count','Rated AC Power kW','Max AC Power kW','Rated Charge Power kW','Max Charge Power kW','Rated Discharge Power kW','Max Discharge Power kW','EPS Rated Power kW','Has Grid Meter','Has EPS','Has Generator Input','Supports Direct Setpoint','Supports TOU','Supports Grid Charge','Supports Discharge To Grid','Supports Zero Export','Source / Datasheet','Verification Status','Notes')
	Set-Row $deviceSpec 2 @(1,'','','','','','','','','','','','','','','','','','','','','','','','','Not checked','')
	$batterySpec = Add-Sheet $workbook 'Battery_Spec' @('Battery Spec ID','Vendor','Model','BMS Protocol','Chemistry','Series Modules','Parallel Modules','Nominal Voltage V','Min Voltage V','Max Voltage V','Nominal Capacity Ah','Nominal Energy kWh','Usable Energy kWh','Static Max Charge Current A','Static Max Discharge Current A','Static Max Charge Power kW','Static Max Discharge Power kW','Minimum SOC %','Maximum SOC %','Reserve SOC %','Min Charge Temperature °C','Max Charge Temperature °C','Min Discharge Temperature °C','Max Discharge Temperature °C','Charge Efficiency %','Discharge Efficiency %','Connected Device Spec ID','Source / Datasheet','Verification Status','Notes')
	Set-Row $batterySpec 2 @(1,'','','','','','','','','','','','','','','','','','','','','','','','','','','','Not checked','')
	$site = Add-Sheet $workbook 'Site_Config_Topology' @('Site Config ID','Site Name','Timezone','Grid Connected','Phase Count','PCC Meter / CT','Meter Location','CT Direction','PV Installed kWp','EPS Present','Critical Load kW','Generator Present','Max Grid Import kW','Max Grid Export kW','Zero Export Required','Grid Charge Allowed','Discharge To Grid Allowed','Reserve SOC %','Optimization Objective','Objective Priority','Device Spec IDs','Battery Spec IDs','Topology Diagram Ref','Approved By','Verification Status','Notes')
	Set-Row $site 2 @(1,'','Asia/Ho_Chi_Minh','','','','','','','','','','','','','','','','','','','','','','Not checked','')

	# Communication profile.
	$modbus = Add-Sheet $workbook 'Modbus_Profile' @('Profile ID','Vendor','Model / Series','Firmware / Protocol Version','Connection Type','Host / Serial Port','TCP Port','Slave ID','Baud Rate','Data Bits','Parity','Stop Bits','Response Timeout ms','Retry Count','Minimum Poll Interval ms','Minimum Write Interval ms','Inter-frame Gap ms','Max Registers Per Read','Supported Read FC','Supported Write FC','Default Address Base','Default Byte Order','Default Word Order','Max Consecutive Failures','Stale Timeout ms','Reconnect Policy','Write Unlock Required','Communication Loss Behavior','Source / Page','Verification Status','Notes')
	Set-Row $modbus 2 @(1,'','','','','','','','','','','','','','','','','','','','','','','','','','','','','Not checked','')

	# Control semantics.
	$control = Add-Sheet $workbook 'Control_Capability' @('Control ID','Vendor','Model / Series','Firmware / Protocol Version','Capability','Command Standard Tag','Enable / Authority Tag','Mode Prerequisite','Unlock Required','Unlock Procedure Ref','Write FC','Write Sequence','Apply / Commit Required','Apply Register / Value','Ack Type','Ack / Readback Tag','Applied Value Tag','Command Raw Min','Command Raw Max','Command Engineering Min','Command Engineering Max','Unit','Sign Convention','Ramp Rate Limit','Minimum Write Interval ms','Command Timeout ms','Heartbeat Required','Heartbeat Interval ms','Communication Loss Behavior','Fallback Mode','Volatile / Persistent','EEPROM Write Risk','Reboot Behavior','Safe Default','Test Log IDs','Verification Status','Blocking Gap','Notes')
	$capabilities = @(
		@('BATTERY_POWER_SETPOINT','control.requested_battery_power','control.authority_status','control.last_command_status','control.applied_battery_power'),
		@('CHARGE_POWER_LIMIT','battery.max_charge_power','control.authority_status','control.last_command_status','battery.max_charge_power'),
		@('DISCHARGE_POWER_LIMIT','battery.max_discharge_power','control.authority_status','control.last_command_status','battery.max_discharge_power'),
		@('CHARGE_CURRENT_LIMIT','control.charge_current_limit','control.authority_status','control.last_command_status','control.charge_current_limit'),
		@('DISCHARGE_CURRENT_LIMIT','control.discharge_current_limit','control.authority_status','control.last_command_status','control.discharge_current_limit'),
		@('GRID_CHARGE_ENABLE','control.grid_charge_enable','control.authority_status','control.last_command_status','control.grid_charge_enable'),
		@('DISCHARGE_TO_GRID_ENABLE','control.discharge_to_grid_enable','control.authority_status','control.last_command_status','control.discharge_to_grid_enable'),
		@('EXPORT_LIMIT','control.export_limit','control.authority_status','control.last_command_status','control.export_limit'),
		@('IMPORT_LIMIT','control.import_limit','control.authority_status','control.last_command_status','control.import_limit'),
		@('EMS_MODE','control.ems_mode','control.remote_enabled','control.last_command_status','control.authority_status'),
		@('TOU_SCHEDULE','control.ems_mode','control.authority_status','control.last_command_status','device.run_mode'),
		@('GENERATOR_START_STOP','generator.start_command; generator.stop_command','control.authority_status','control.last_command_status','generator.run_status')
	)
	$r = 2; foreach ($capability in $capabilities) { Set-Row $control $r @(($r - 1),'','','',$capability[0],$capability[1],$capability[2],'','Unknown','','','','Unknown','','Status tag',$capability[3],$capability[4],'','','','','','','','','','Unknown','','','','Unknown','Unknown','','','','Not checked','Required vendor semantics and device test missing',''); $r++ }

	# External inputs.
	$external = Add-Sheet $workbook 'External_Data_Optimization' @('Input ID','Site Config ID','Input Type','Provider / Source','Unit','Resolution min','Forecast Horizon h','Timezone','Update Interval min','Missing Data Policy','Quality / Confidence Field','Required For Profile','Enabled','Verification Status','Notes')
	$externalRows = @(
		@('external.import_tariff',1,'Import Tariff','','currency/kWh',15,24,'Asia/Ho_Chi_Minh','','Fail closed / static fallback','','TOU','No','Not checked',''),
		@('external.export_tariff',1,'Export Tariff','','currency/kWh',15,24,'Asia/Ho_Chi_Minh','','Fail closed / no export arbitrage','','TOU','No','Not checked',''),
		@('external.pv_forecast',1,'PV Forecast','','kW',15,48,'Asia/Ho_Chi_Minh','','Persistence forecast','','Shadow; TOU','No','Not checked',''),
		@('external.load_forecast',1,'Load Forecast','','kW',15,48,'Asia/Ho_Chi_Minh','','Moving average fallback','','Shadow; Peak shaving','No','Not checked',''),
		@('external.battery_degradation_cost',1,'Battery Degradation Cost','','currency/kWh',0,0,'Asia/Ho_Chi_Minh','','Disable arbitrage if missing','','TOU','No','Not checked','')
	)
	$r = 2; foreach ($entry in $externalRows) { Set-Row $external $r $entry; $r++ }

	# Readiness gate.
	$readiness = Add-Sheet $workbook 'Readiness_Matrix' @('Assessment ID','Vendor','Model / Series','Firmware','Profile','Applicability Confirmed','Required Tags Complete','No Mapped-Verify Blocking Items','Modbus Semantics Verified','Control Capability Verified','Read Tests Passed','Write / Readback Tests Passed','Fallback / Watchdog Tests Passed','Site / Device / Battery Specs Complete','External Inputs Complete','Status','Blocking Gaps','Evidence / Test IDs','Assessed By','Assessed Date','Notes')
	$profiles = @('Monitoring','Shadow','Closed-loop','Zero-export','TOU','Backup')
	$r = 2; foreach ($profile in $profiles) { Set-Row $readiness $r @(($r - 1),'','','',$profile,'No','No','No','No','No','No','No','No','No','Conditional','Blocked','Complete required mappings and tests','','','',''); $r++ }

	# Extend Test_Log for write, reboot and fail-safe commissioning.
	$testLog = $workbook.Worksheets.Item('Test_Log')
	$testHeaders = @('Test Type','Precondition / Initial Mode','Requested Engineering Value','Requested Raw Value','Write Request Hex','Write Response Hex','Modbus Exception','Readback Register','Readback Raw Value','Applied Engineering Value','Command Latency ms','Expected Device Behavior','Observed Device Behavior','Rollback Command','Rollback Result','Persistence After Reboot','Behavior After Communication Loss','Watchdog / Fallback Result','Safety Interlock Result')
	for ($index = 0; $index -lt $testHeaders.Count; $index++) { $testLog.Cells.Item(1, 24 + $index).Value2 = $testHeaders[$index] }
	Set-HeaderStyle $testLog 42
	$testLog.Range('X:AP').ColumnWidth = 20
	Add-ValidationList $testLog.Range('X2:X300') @('Read','Write','Readback','Fallback','Reboot','Communication Loss','Safety Interlock')

	# Extend field guide.
	$fieldGuide = $workbook.Worksheets.Item('Field_Guide')
	$fieldRows = @(
		@('Address Base / Protocol Offset','Có','Người tích hợp','Phân biệt địa chỉ hiển thị trong tài liệu và offset thật gửi trong frame.'),
		@('Byte Order / Word Order','Có với multi-word','Người tích hợp','Lưu bằng cột cấu trúc; phải kiểm chứng mọi U32/S32/Float32.'),
		@('Invalid/Sentinel Values','Có nếu tài liệu nêu','Người tích hợp','Giá trị như FFFF không được đưa vào thuật toán.'),
		@('Write Prerequisite / Authority','Bắt buộc cho control','Người tích hợp','Mode, unlock và quyền điều khiển trước khi ghi.'),
		@('Ack / Readback / Applied Value','Bắt buộc cho control','Người tích hợp','Chứng minh thiết bị nhận và áp dụng lệnh.'),
		@('Timeout / Watchdog / Fallback','Bắt buộc cho control','Người tích hợp','Xác định trạng thái an toàn khi mất EMS/Modbus.'),
		@('Persistence / EEPROM Risk','Bắt buộc cho RW','Người tích hợp','Tránh ghi cấu hình persistent mỗi chu kỳ điều khiển.'),
		@('Applicability / Requirement Profile','Có','EMS designer','Đánh giá completeness theo topology/use case, không theo tổng số tag.'),
		@('Readiness Status','Có','Commissioning lead','Chỉ Ready khi mapping và bằng chứng test đều đạt.')
	)
	$r = $fieldGuide.Cells.Item($fieldGuide.Rows.Count, 1).End($xlUp).Row + 1
	foreach ($entry in $fieldRows) { Set-Row $fieldGuide $r $entry; $r++ }
	$fieldGuide.Columns.Item('A:D').AutoFit() | Out-Null

	# Global usability formatting.
	foreach ($sheet in $workbook.Worksheets) {
		$sheet.UsedRange.WrapText = $true
		$sheet.UsedRange.VerticalAlignment = -4160
		$sheet.UsedRange.Borders.LineStyle = 1
		$sheet.UsedRange.Borders.Color = 0xD9D9D9
	}
	$readme.Activate()
	$workbook.Save()
	$workbook.Close($true)
} finally {
	$excel.Quit()
	[System.Runtime.InteropServices.Marshal]::ReleaseComObject($excel) | Out-Null
	[GC]::Collect()
	[GC]::WaitForPendingFinalizers()
}

Write-Output $target
