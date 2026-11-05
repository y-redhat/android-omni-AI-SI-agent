@echo off
echo Recombining split APK parts...
copy /b "POPO-01o-beta Ver 1.0.0-beta.apk.part001"+"POPO-01o-beta Ver 1.0.0-beta.apk.part002"+"POPO-01o-beta Ver 1.0.0-beta.apk.part003"+"POPO-01o-beta Ver 1.0.0-beta.apk.part004"+"POPO-01o-beta Ver 1.0.0-beta.apk.part005" "POPO-01o-beta Ver 1.0.0-beta.apk"
python join_apks.py 2>nul
echo Done!
