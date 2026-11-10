@echo off
echo Recombining split APK parts for POPO-01o-beta...
copy /b "POPO-01o-β Ver 1.0.0-beta.apk.part001"+"POPO-01o-β Ver 1.0.0-beta.apk.part002"+"POPO-01o-β Ver 1.0.0-beta.apk.part003"+"POPO-01o-β Ver 1.0.0-beta.apk.part004"+"POPO-01o-β Ver 1.0.0-beta.apk.part005" "POPO-01o-β Ver 1.0.0-beta.apk"
python join_apks.py 2>nul
echo Done!
