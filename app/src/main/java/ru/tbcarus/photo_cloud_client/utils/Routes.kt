package ru.tbcarus.photo_cloud_client.utils

object Routes {
    const val Network = "network"
    const val Login = "auth"
    const val Settings = "settings"
    const val Profile = "profile"
    const val Library = "library"
    const val Files = "files"
    const val CameraActivity = "activity/camera"
    const val CameraAllFiles = "activity/camera/all"
    const val FolderActivity = "activity/folders"
    const val FolderDetails = "activity/folders/{sourceId}"
    const val TransferActivity = "activity/transfers"
    const val TransferDetails = "activity/transfers/{operationId}"
    val activityDetails = setOf(CameraActivity, CameraAllFiles, FolderActivity, FolderDetails, TransferActivity, TransferDetails)
    fun isActivity(route: String?) = route == Files || route in activityDetails
    // Не вкладка нижней панели: открывается колокольчиком верхней панели.
    const val Notifications = "notifications"
}
