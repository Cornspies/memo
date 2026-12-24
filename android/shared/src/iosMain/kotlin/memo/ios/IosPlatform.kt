package memo.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import memo.ui.Platform
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitWeekday
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSDate
import platform.Foundation.NSDateComponents
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterMediumStyle
import platform.Foundation.NSDateFormatterNoStyle
import platform.Foundation.NSDateFormatterShortStyle
import platform.Foundation.NSFileManager
import platform.Foundation.NSRelativeDateTimeFormatter
import platform.Foundation.NSRelativeDateTimeFormatterUnitsStyleFull
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToURL
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIPasteboard
import platform.UIKit.UIPasteboardOptionLocalOnly
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTTypeImage
import platform.UniformTypeIdentifiers.UTTypeUTF8PlainText
import platform.darwin.NSObject

@OptIn(ExperimentalForeignApi::class)
internal class IosPlatform : Platform {
    var rootViewController: UIViewController? = null

    // Keep strong references to UIKit delegates while pickers are presented.
    private var activePickerDelegate: NSObject? = null
    private var activeExportDelegate: NSObject? = null

    private fun nsDate(ms: Long): NSDate = NSDate.dateWithTimeIntervalSince1970(ms / 1000.0)

    private fun NSDate.toMs(): Long = (timeIntervalSince1970 * 1000.0).toLong()

    private fun topPresenter(): UIViewController? {
        var vc = rootViewController ?: return null
        while (vc.presentedViewController != null) {
            vc = vc.presentedViewController!!
        }
        return vc
    }

    override suspend fun pickImage(): String? {
        val result = CompletableDeferred<String?>()
        withContext(Dispatchers.Main) {
            val presenter = topPresenter()
            if (presenter == null) {
                result.complete(null)
                return@withContext
            }
            val config =
                PHPickerConfiguration().apply {
                    selectionLimit = 1L
                    filter = PHPickerFilter.imagesFilter
                }
            val picker = PHPickerViewController(configuration = config)
            val delegate =
                object : NSObject(), PHPickerViewControllerDelegateProtocol {
                    override fun picker(picker: PHPickerViewController, didFinishPicking: List<*>) {
                        picker.dismissViewControllerAnimated(true, completion = null)
                        val picked = didFinishPicking.firstOrNull() as? PHPickerResult
                        if (picked == null) {
                            activePickerDelegate = null
                            result.complete(null)
                            return
                        }
                        val provider = picked.itemProvider
                        if (!provider.hasItemConformingToTypeIdentifier(UTTypeImage.identifier)) {
                            activePickerDelegate = null
                            result.complete(null)
                            return
                        }
                        // As a file: the image may be too large for memory. iOS deletes it after this callback.
                        provider.loadFileRepresentationForTypeIdentifier(UTTypeImage.identifier) { file, _ ->
                            activePickerDelegate = null
                            if (file == null) {
                                result.complete(null)
                                return@loadFileRepresentationForTypeIdentifier
                            }
                            val path = NSTemporaryDirectory() + "memo-pick-${NSUUID().UUIDString}.img"
                            val url = NSURL.fileURLWithPath(path)
                            val ok = NSFileManager.defaultManager.copyItemAtURL(file, toURL = url, error = null)
                            result.complete(if (ok) path else null)
                        }
                    }
                }
            activePickerDelegate = delegate
            picker.delegate = delegate
            presenter.presentViewController(picker, animated = true, completion = null)
        }
        return result.await()
    }

    override suspend fun saveFile(name: String, mime: String, bytes: ByteArray): Boolean {
        val result = CompletableDeferred<Boolean>()
        val safeName = name.substringAfterLast('/').ifBlank { "memo-export.zip" }
        val tmpDir = NSTemporaryDirectory() + "memo-export-${NSUUID().UUIDString}"
        val fm = NSFileManager.defaultManager
        fm.createDirectoryAtPath(tmpDir, withIntermediateDirectories = true, attributes = null, error = null)
        val url = NSURL.fileURLWithPath("$tmpDir/$safeName")
        if (!bytes.toNSData().writeToURL(url, atomically = true)) {
            fm.removeItemAtPath(tmpDir, error = null)
            return false
        }
        withContext(Dispatchers.Main) {
            val presenter = topPresenter()
            if (presenter == null) {
                fm.removeItemAtPath(tmpDir, error = null)
                result.complete(false)
                return@withContext
            }
            val picker = UIDocumentPickerViewController(forExportingURLs = listOf(url), asCopy = true)
            val delegate =
                object : NSObject(), UIDocumentPickerDelegateProtocol {
                    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
                        activeExportDelegate = null
                        fm.removeItemAtPath(tmpDir, error = null)
                        result.complete(true)
                    }

                    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
                        activeExportDelegate = null
                        fm.removeItemAtPath(tmpDir, error = null)
                        result.complete(false)
                    }
                }
            activeExportDelegate = delegate
            picker.delegate = delegate
            presenter.presentViewController(picker, animated = true, completion = null)
        }
        return result.await()
    }

    override fun copy(text: String) {
        // Keep copied text (including recovery keys) local to this device.
        UIPasteboard.generalPasteboard.setItems(
            listOf(mapOf(UTTypeUTF8PlainText.identifier to text)),
            options = mapOf(UIPasteboardOptionLocalOnly to true),
        )
    }

    override fun darkBars(dark: Boolean) {
        rootViewController?.overrideUserInterfaceStyle =
            if (dark) UIUserInterfaceStyle.UIUserInterfaceStyleDark else UIUserInterfaceStyle.UIUserInterfaceStyleLight
    }

    override fun dateTime(ms: Long): String =
        NSDateFormatter().apply {
            dateStyle = NSDateFormatterMediumStyle
            timeStyle = NSDateFormatterShortStyle
        }.stringFromDate(nsDate(ms))

    override fun date(ms: Long): String =
        NSDateFormatter().apply {
            dateStyle = NSDateFormatterMediumStyle
            timeStyle = NSDateFormatterNoStyle
        }.stringFromDate(nsDate(ms))

    override fun relative(ms: Long): String {
        val now = NSDate()
        val diff = now.timeIntervalSince1970 - (ms / 1000.0)
        if (diff < 60.0) return "just now"
        return NSRelativeDateTimeFormatter().apply {
            unitsStyle = NSRelativeDateTimeFormatterUnitsStyleFull
        }.localizedStringForDate(nsDate(ms), relativeToDate = now)
    }

    override fun today(): Long = NSCalendar.currentCalendar.startOfDayForDate(NSDate()).toMs()

    override fun dayStart(ms: Long): Long = NSCalendar.currentCalendar.startOfDayForDate(nsDate(ms)).toMs()

    override fun addDays(day: Long, days: Int): Long {
        val cal = NSCalendar.currentCalendar
        val added = cal.dateByAddingUnit(NSCalendarUnitDay, value = days.toLong(), toDate = nsDate(day), options = 0u) ?: nsDate(day)
        return cal.startOfDayForDate(added).toMs()
    }

    override fun monthStart(day: Long, months: Int): Long {
        val cal = NSCalendar.currentCalendar
        val parts = cal.components(NSCalendarUnitYear or NSCalendarUnitMonth, fromDate = nsDate(day))
        val firstOfMonth =
            NSDateComponents().apply {
                year = parts.year
                month = parts.month
                this.day = 1L
            }
        val start = cal.dateFromComponents(firstOfMonth) ?: nsDate(day)
        val shifted =
            if (months == 0) {
                start
            } else {
                cal.dateByAddingUnit(NSCalendarUnitMonth, value = months.toLong(), toDate = start, options = 0u) ?: start
            }
        return cal.startOfDayForDate(shifted).toMs()
    }

    override fun weekday(day: Long): Int {
        // NSCalendar uses 1 = Sunday .. 7 = Saturday; Platform expects 1 = Monday .. 7 = Sunday.
        val ns = NSCalendar.currentCalendar.component(NSCalendarUnitWeekday, fromDate = nsDate(day)).toInt()
        return ((ns + 5) % 7) + 1
    }

    override fun dayOfMonth(day: Long): Int =
        NSCalendar.currentCalendar.component(NSCalendarUnitDay, fromDate = nsDate(day)).toInt()

    override fun monthName(day: Long): String =
        NSDateFormatter().apply { dateFormat = "LLLL yyyy" }.stringFromDate(nsDate(day))

    override fun dayLabel(day: Long): String {
        val cal = NSCalendar.currentCalendar
        val date = nsDate(day)
        if (cal.isDateInToday(date)) return "Today"
        if (cal.isDateInYesterday(date)) return "Yesterday"
        val year = cal.component(NSCalendarUnitYear, fromDate = date)
        val thisYear = cal.component(NSCalendarUnitYear, fromDate = NSDate())
        return NSDateFormatter().apply {
            dateFormat = if (year == thisYear) "EEEE, d MMMM" else "EEEE, d MMMM yyyy"
        }.stringFromDate(date)
    }
}
